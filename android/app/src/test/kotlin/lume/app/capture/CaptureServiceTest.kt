package lume.app.capture

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import lume.app.Recorder
import lume.app.SettingsStore
import lume.app.ui.RecorderNotification
import lume.core.Event
import lume.core.Notice
import lume.core.NoticeCode
import lume.core.OutputListener
import lume.core.OutputStats
import lume.core.Rec
import lume.core.RecorderState
import lume.core.SavedVideo
import lume.core.Settings
import lume.core.VideoKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.time.Duration

/** O serviço de verdade, com a sessão (projeção, encoder, arquivo) e o conteúdo das notificações trocados. */
@RunWith(AndroidJUnit4::class)
@Config(
    sdk = [36],
    application = Application::class,
    shadows = [CaptureServiceTest.FakeSession::class, CaptureServiceTest.FakeNotification::class],
    instrumentedPackages = ["lume.app.capture", "lume.app.ui"],
)
class CaptureServiceTest {
    @Implements(CaptureSession::class)
    internal class FakeSession {
        @Implementation fun __constructor__(
            context: Context, code: Int, consent: Intent, settings: Settings, replay: Boolean,
            listener: OutputListener, stopped: () -> Unit,
        ) {
            Fake.settings = settings
            Fake.listener = listener
            Fake.projectionStopped = stopped
        }

        @Implementation fun open() {
            Fake.calls += "abre"
            Fake.openError?.let { throw it }
        }

        @Implementation fun close() {
            Thread.sleep(50)
            Fake.onClose()
            Fake.calls += "fecha"
        }

        @Implementation fun getStats() = Fake.stats
        @Implementation fun getReplaySeconds() = 30
        @Implementation fun beginRecording() { Fake.calls += "grava" }
        @Implementation fun pauseRecording() { Fake.calls += "pausa" }
        @Implementation fun resumeRecording() { Fake.calls += "continua" }
        @Implementation fun endRecording() { Fake.calls += "termina" }
        @Implementation fun saveReplay() { Fake.calls += "replay" }
        @Implementation fun suspendVideo(suspended: Boolean) { Fake.calls += "dorme=$suspended" }
        @Implementation fun requestKeyframe() { Fake.calls += "chave" }
    }

    @Implements(RecorderNotification::class)
    class FakeNotification {
        @Implementation fun createChannels(context: Context) = Unit

        @Implementation fun session(
            context: Context, state: RecorderState, notices: List<Notice>, startedAtMs: Long?, recordedUs: Long, replaySeconds: Int,
        ): Notification {
            Fake.notifications++
            return Notification.Builder(context, "c").setContentText("$state ${startedAtMs != null}").build()
        }

        @Implementation fun result(context: Context, saved: List<SavedVideo>, notice: Notice?): Notification {
            Fake.results += (saved.joinToString("+") { it.name }.ifEmpty { null } to notice?.code)
            return Notification.Builder(context, "c").build()
        }
    }

    private object Fake {
        val calls: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        val results = mutableListOf<Pair<String?, NoticeCode?>>()
        @Volatile var openError: Exception? = null
        @Volatile var onClose: () -> Unit = {}
        @Volatile var stats = OutputStats()
        var settings: Settings? = null
        lateinit var listener: OutputListener
        lateinit var projectionStopped: () -> Unit
        var notifications = 0

        fun reset() {
            calls.clear(); results.clear(); openError = null; onClose = {}; stats = OutputStats(); settings = null; notifications = 0
        }
    }

    private val app: Application = RuntimeEnvironment.getApplication()
    private var service: ServiceController<CaptureService>? = null

    @Before fun reset() {
        Fake.reset()
        SettingsStore.get(app).update { Settings() }
    }

    @After fun idleAtEnd() {
        if (Recorder.state.value != RecorderState.Idle) {
            Recorder.dispatch(Event.End)
            until("parar") { Recorder.state.value == RecorderState.Idle }
        }
        for (code in NoticeCode.entries) Recorder.clear(code)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun until(what: String, condition: () -> Boolean) {
        val limit = System.nanoTime() + 5_000_000_000
        while (true) {
            idle()
            if (condition()) return
            if (System.nanoTime() > limit) fail("esperando $what; estado ${Recorder.state.value}")
            Thread.sleep(2)
        }
    }

    private fun video(kind: VideoKind, name: String) = SavedVideo("content://$name", name, kind, 1000, 10, 2, 2, 0)

    private fun codes() = Recorder.notices.value.map { it.code }

    private fun request(record: Boolean = true, replay: Boolean = false) =
        Recorder.start(app, record, replay, -1, Intent("consentimento"))

    /** Entrega ao serviço o Intent que o app mandou. */
    private fun deliver() {
        val intent = shadowOf(app).nextStartedService
        assertNotNull("o serviço deveria ter sido iniciado", intent)
        service = Robolectric.buildService(CaptureService::class.java, intent).create().startCommand(0, 1)
    }

    private fun begin(record: Boolean = true, replay: Boolean = false) {
        request(record, replay)
        deliver()
        until("começar") { Recorder.state.value is RecorderState.Active }
    }

    private fun press(action: String) {
        service!!.withIntent(CaptureService.action(app, action)).startCommand(0, 2)
        idle()
    }

    private fun waitClosed() {
        until("encerrar") { Recorder.state.value == RecorderState.Idle }
        val shadow = shadowOf(service!!.get())
        assertTrue(shadow.isStoppedBySelf)
        assertTrue(shadow.isForegroundStopped)
        assertNull(Recorder.performer)
    }

    @Test fun `grava, pausa, continua e para pelos botoes`() {
        begin()
        val shadow = shadowOf(service!!.get())
        assertEquals(RecorderNotification.SESSION_ID, shadow.lastForegroundNotificationId)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, service!!.get().foregroundServiceType)
        press(CaptureService.ACTION_PAUSE)
        press(CaptureService.ACTION_RESUME)
        Fake.onClose = {
            Fake.listener.onSaved(video(VideoKind.RECORDING, "v"))
            Fake.listener.onRecordingEnded(null)
        }
        press(CaptureService.ACTION_STOP)
        assertEquals("o arquivo fecha antes de o serviço sair", RecorderState.Stopping, Recorder.state.value)
        assertFalse(shadow.isStoppedBySelf)
        waitClosed()
        assertEquals(listOf("abre", "grava", "pausa", "dorme=true", "dorme=false", "continua", "fecha"), Fake.calls)
        assertEquals(listOf("v" to null), Fake.results)
        assertEquals("v", Recorder.lastSaved.value?.name)
        assertEquals(listOf(NoticeCode.RECORDING_SAVED), codes())
    }

    @Test fun `com replay, cada resultado sai na hora e uma vez`() {
        begin(record = true, replay = true)
        press(CaptureService.ACTION_SAVE_REPLAY)
        Fake.listener.onSaved(video(VideoKind.REPLAY, "r"))
        Fake.listener.onReplayEnded(null)
        press(CaptureService.ACTION_STOP)
        // A tela girou: duas partes, um aviso só.
        Fake.listener.onSaved(video(VideoKind.RECORDING, "v"))
        Fake.listener.onSaved(video(VideoKind.RECORDING, "w"))
        Fake.listener.onRecordingEnded(null)
        idle()
        assertEquals(RecorderState.Active(Rec.OFF, replay = true), Recorder.state.value)
        assertEquals(listOf("r" to null, "v+w" to null), Fake.results)
        press(CaptureService.ACTION_END)
        waitClosed()
        assertEquals(2, Fake.results.size)
    }

    @Test fun `tela apagada encerra com o motivo certo`() {
        begin()
        Fake.onClose = {
            // A projeção que cai junto não troca o motivo.
            Recorder.dispatch(Event.Abort(Notice(NoticeCode.STOP_BY_SYSTEM)))
            Fake.listener.onSaved(video(VideoKind.RECORDING, "v"))
            Fake.listener.onRecordingEnded(null)
        }
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle()
        waitClosed()
        assertEquals(listOf(NoticeCode.STOP_SCREEN_LOCKED, NoticeCode.RECORDING_SAVED), codes())
        assertEquals(listOf("v" to NoticeCode.STOP_SCREEN_LOCKED), Fake.results)
    }

    @Test fun `projecao encerrada pelo sistema com a tela ligada`() {
        begin()
        Fake.projectionStopped()
        waitClosed()
        assertEquals(listOf(NoticeCode.STOP_BY_SYSTEM), codes())
    }

    @Test fun `falha ao abrir libera, avisa e deixa tentar de novo`() {
        Fake.openError = NoEncoderException(null)
        request()
        deliver()
        waitClosed()
        assertEquals(listOf("abre", "fecha"), Fake.calls)
        assertEquals(listOf<Pair<String?, NoticeCode?>>(null to NoticeCode.START_NO_ENCODER), Fake.results)
        Fake.openError = null
        begin()
        assertTrue("avisos da tentativa anterior somem", codes().isEmpty())
    }

    @Test fun `sistema recusa o servico`() {
        val refusing = object : ContextWrapper(app) {
            override fun getApplicationContext() = this
            override fun startForegroundService(service: Intent): ComponentName = throw IllegalStateException("em segundo plano")
        }
        Recorder.start(refusing, true, false, -1, Intent())
        idle()
        assertEquals(RecorderState.Idle, Recorder.state.value)
        assertEquals(listOf(NoticeCode.START_FAILED), codes())
    }

    @Test fun `sistema recusa o primeiro plano`() {
        request()
        val intent = shadowOf(app).nextStartedService
        service = Robolectric.buildService(CaptureService::class.java, intent).create()
        shadowOf(service!!.get()).setThrowInStartForeground(SecurityException("sem consentimento"))
        service!!.startCommand(0, 1)
        until("desistir") { Recorder.state.value == RecorderState.Idle }
        assertEquals(listOf(NoticeCode.START_FAILED), codes())
        assertTrue(shadowOf(service!!.get()).isStoppedBySelf)
        assertTrue(Fake.calls.isEmpty())
    }

    @Test fun `desistir antes de o servico subir nao abre nada`() {
        request()
        Recorder.dispatch(Event.End)
        assertEquals(RecorderState.Idle, Recorder.state.value)
        deliver()
        idle()
        assertTrue(Fake.calls.isEmpty())
        val shadow = shadowOf(service!!.get())
        assertEquals("o prazo de startForeground foi cumprido", RecorderNotification.SESSION_ID, shadow.lastForegroundNotificationId)
        assertTrue(shadow.isStoppedBySelf)
    }

    @Test fun `botao antigo sem sessao so encerra o servico`() {
        service = Robolectric.buildService(CaptureService::class.java, CaptureService.action(app, CaptureService.ACTION_STOP))
            .create().startCommand(0, 1)
        assertTrue(shadowOf(service!!.get()).isStoppedBySelf)
        for (event in listOf(Event.Started, Event.SaveReplay, Event.RecordingEnded(null), Event.Closed)) Recorder.dispatch(event)
        assertEquals(RecorderState.Idle, Recorder.state.value)
    }

    @Test fun `servico derrubado no meio termina o arquivo antes de sair`() {
        begin()
        service!!.destroy()
        assertTrue("fecha" in Fake.calls)
        until("encerrar") { Recorder.state.value == RecorderState.Idle }
        assertEquals(listOf(NoticeCode.STOP_BY_SYSTEM), codes())
    }

    @Test fun `tirar o app dos recentes nao para`() {
        begin()
        service!!.get().onTaskRemoved(Intent())
        idle()
        assertEquals(RecorderState.Active(Rec.RECORDING, replay = false), Recorder.state.value)
    }

    @Test fun `tipo microfone so com permissao`() {
        SettingsStore.get(app).update { it.copy(mic = true) }
        begin()
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, service!!.get().foregroundServiceType)
        Recorder.dispatch(Event.End)
        waitClosed()

        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        begin()
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            service!!.get().foregroundServiceType,
        )
        assertTrue(Fake.settings!!.mic)
    }

    @Config(sdk = [30])
    @Test fun `no Android 11 o som do jogo tambem pede o tipo microfone`() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        begin()
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            service!!.get().foregroundServiceType,
        )
    }

    @Test fun `sistema que trava ao publicar nao prende o app em salvando`() {
        begin()
        val release = java.util.concurrent.CountDownLatch(1)
        Fake.onClose = { release.await() }
        Recorder.dispatch(Event.End)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(59))
        assertEquals(RecorderState.Stopping, Recorder.state.value)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(RecorderState.Idle, Recorder.state.value)
        assertEquals(listOf(NoticeCode.STOP_WRITE_FAILED), codes())
        release.countDown()
        until("a thread terminar") { "fecha" in Fake.calls }
        idle()
        assertEquals(1, Fake.results.size)
    }

    @Test fun `replay salvo desmente o que falhou antes`() {
        Recorder.tell(Notice(NoticeCode.REPLAY_EMPTY))
        Recorder.tell(Notice(NoticeCode.REPLAY_LOW_SPACE))
        Recorder.tell(Notice(NoticeCode.REPLAY_SAVED))
        assertEquals(listOf(NoticeCode.REPLAY_SAVED), codes())
    }

    @Test fun `avisos que duram somem com a sessao`() {
        begin()
        Recorder.tell(Notice(NoticeCode.MIC_SILENCED))
        Recorder.dispatch(Event.End)
        waitClosed()
        assertTrue(codes().isEmpty())
    }

    @Test fun `mede so com alguem olhando e nao reemite a notificacao por segundo`() {
        begin()
        idle()
        Fake.stats = OutputStats(recordedUs = 5_000_000)
        val before = Fake.notifications
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        assertEquals("ninguém coleta", OutputStats(), Recorder.stats.value)

        val screen = CoroutineScope(Dispatchers.Main)
        screen.launch { Recorder.stats.collect {} }
        until("medir") { Recorder.stats.value.recordedUs == 5_000_000L }
        Fake.stats = OutputStats(recordedUs = 6_000_000)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(6_000_000L, Recorder.stats.value.recordedUs)
        assertEquals(before, Fake.notifications)

        screen.cancel()
        idle()
        Fake.stats = OutputStats(recordedUs = 9_000_000)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(6_000_000L, Recorder.stats.value.recordedUs)

        Recorder.dispatch(Event.End)
        waitClosed()
        val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
        assertNull("a da sessão não volta depois do fim", manager.getNotification(RecorderNotification.SESSION_ID))
    }
}
