package lume.app.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.lang.reflect.Proxy
import lume.app.R
import lume.app.Recorder
import lume.app.SettingsStore
import lume.app.capture.CaptureService
import lume.core.Notice
import lume.core.NoticeCode
import lume.core.Rec
import lume.core.RecorderState
import lume.core.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Permissões, notificações e bloco rápido: o que conversa com o sistema. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class, qualifiers = "pt-rBR")
class SystemTest {
    private val app = RuntimeEnvironment.getApplication()
    private val store = SettingsStore.get(app)

    /** Recorder e SettingsStore são um por processo, e os testes dividem o processo. */
    @After fun clean() {
        Recorder.notices.value.forEach { Recorder.clear(it.code) }
        store.update { Settings() }
    }

    private fun consent() = Robolectric.buildActivity(ConsentActivity::class.java, ConsentActivity.intent(app, record = true, replay = false)).setup()
    private fun permission(activity: Activity) = shadowOf(activity).lastRequestedPermission?.requestedPermissions?.toList()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun prepare(audio: Boolean, askedAudio: Boolean = false, askedNotifications: Boolean = true) {
        store.update { it.copy(gameAudio = audio, mic = false) }
        store.askedAudio = askedAudio
        store.askedNotifications = askedNotifications
    }

    @Test fun `sem som vai direto para a captura e recusar vira aviso`() {
        prepare(audio = false)
        val activity = consent().get()
        idle()
        val ask = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("não pediu a captura", ask)
        shadowOf(activity).receiveResult(ask.intent, Activity.RESULT_CANCELED, null)
        idle()
        assertTrue(activity.isFinishing)
        assertEquals(listOf(NoticeCode.START_DENIED), Recorder.notices.value.map { it.code })
        assertEquals(RecorderState.Idle, Recorder.state.value)
    }

    @Test fun `um app so deixa o usuario escolher o jogo`() {
        fun asked(oneApp: Boolean): MediaProjectionConfig? {
            prepare(audio = false)
            store.update { it.copy(oneApp = oneApp) }
            val activity = consent().get()
            idle()
            val intent = shadowOf(activity).nextStartedActivityForResult.intent
            return intent.getParcelableExtra("android.media.projection.extra.EXTRA_MEDIA_PROJECTION_CONFIG", MediaProjectionConfig::class.java)
        }
        assertEquals(MediaProjectionConfig.createConfigForDefaultDisplay(), asked(oneApp = false))
        assertEquals(MediaProjectionConfig.createConfigForUserChoice(), asked(oneApp = true))
    }

    @Test fun `audio negado segue para a captura`() {
        prepare(audio = true, askedAudio = true)
        val activity = consent().get()
        idle()
        assertNull("já respondeu que não: não pergunta a cada gravação", permission(activity))
        assertNotNull(shadowOf(activity).nextStartedActivityForResult)
        store.update { it.copy(mic = true) }
        assertFalse("ligar o microfone volta a perguntar", store.askedAudio)
    }

    @Test fun `primeira vez explica antes de pedir`() {
        prepare(audio = true)
        val activity = consent().get()
        idle()
        assertNull(permission(activity))
        assertFalse(store.askedAudio)
        assertFalse(activity.isFinishing)
    }

    @Test fun `notificacao so e pedida uma vez`() {
        prepare(audio = false, askedNotifications = false)
        val activity = consent().get()
        idle()
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), permission(activity))
        assertTrue(store.askedNotifications)
    }

    @Test fun `girar a tela nao pede a captura de novo`() {
        prepare(audio = false)
        val controller = consent()
        idle()
        assertNotNull(shadowOf(controller.get()).nextStartedActivityForResult)
        controller.recreate()
        idle()
        assertNull(shadowOf(controller.get()).nextStartedActivityForResult)
        assertFalse(controller.get().isFinishing)
    }

    @Test fun `toque repetido refaz a pergunta que o sistema fechou`() {
        prepare(audio = false)
        val controller = consent()
        idle()
        val activity = controller.get()
        val first = shadowOf(activity).nextStartedActivityForResult
        controller.newIntent(ConsentActivity.intent(app, record = false, replay = true))
        shadowOf(activity).receiveResult(first.intent, Activity.RESULT_CANCELED, null)
        idle()
        assertFalse(activity.isFinishing)
        assertNotNull(shadowOf(activity).nextStartedActivityForResult)
        assertFalse(activity.intent.getBooleanExtra(ConsentActivity.EXTRA_RECORD, true))
        assertTrue(Recorder.notices.value.isEmpty())
    }

    private fun session(state: RecorderState, notices: List<Notice> = emptyList(), startedAt: Long? = null, us: Long = 0) =
        RecorderNotification.session(app, state, notices, startedAt, us, 30)
    private fun Notification.titles() = actions.orEmpty().map { it.title.toString() }
    private fun Notification.extra(key: String) = extras.getCharSequence(key)?.toString()

    @Test fun `botoes por estado, no maximo tres`() {
        fun titles(rec: Rec, replay: Boolean, saving: Boolean = false) = session(RecorderState.Active(rec, replay, saving)).titles()
        assertEquals(listOf("Salvar últimos 30 s", "Pausar", "Parar"), titles(Rec.RECORDING, true))
        assertEquals(listOf("Pausar", "Parar"), titles(Rec.RECORDING, false))
        assertEquals(listOf("Pausar", "Parar"), titles(Rec.RECORDING, true, saving = true))
        assertEquals(listOf("Continuar", "Parar"), titles(Rec.PAUSED, false))
        assertEquals(listOf("Salvar últimos 30 s", "Gravar", "Encerrar sessão"), titles(Rec.OFF, true))
        assertEquals(listOf("Cancelar"), session(RecorderState.Starting(record = true, replay = false)).titles())
        assertEquals(emptyList<String>(), session(RecorderState.Stopping).titles())
        val sent = shadowOf(session(RecorderState.Active(Rec.RECORDING, true)).actions[0].actionIntent)
        assertEquals(CaptureService.ACTION_SAVE_REPLAY, sent.savedIntent.action)
        assertTrue(sent.isService && sent.isImmutable)
    }

    @Test fun `cronometro do sistema so gravando e aviso no texto`() {
        val live = session(RecorderState.Active(Rec.RECORDING, false), listOf(Notice(NoticeCode.MIC_SILENCED), Notice(NoticeCode.REPLAY_SAVED)), 1_000)
        assertTrue(live.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
        assertEquals(1_000L, live.`when`)
        assertEquals("Gravando", live.extra(Notification.EXTRA_TITLE))
        assertTrue(live.extra(Notification.EXTRA_TEXT)!!.startsWith("Outro app está usando o microfone"))
        val paused = session(RecorderState.Active(Rec.PAUSED, false), us = 767_000_000)
        assertFalse(paused.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
        assertEquals("Pausado em 12:47", paused.extra(Notification.EXTRA_TITLE))
    }

    @Test fun `canais nao fazem barulho no jogo`() {
        RecorderNotification.createChannels(app)
        RecorderNotification.createChannels(app)
        val manager = app.getSystemService(NotificationManager::class.java)
        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(RecorderNotification.SESSION_CHANNEL).importance)
        val result = manager.getNotificationChannel(RecorderNotification.RESULT_CHANNEL)
        assertNull(result.sound)
        assertFalse(result.shouldVibrate())
    }

    @Test fun `resultado abre o video e diz o motivo`() {
        val video = sampleVideos[0]
        val saved = RecorderNotification.result(app, listOf(video), Notice(NoticeCode.STOP_LOW_SPACE))
        assertEquals("A gravação parou", saved.extra(Notification.EXTRA_TITLE))
        assertTrue(saved.extra(Notification.EXTRA_BIG_TEXT)!!.contains("12:47"))
        assertEquals(listOf("Assistir", "Compartilhar"), saved.titles())
        assertEquals(video.uri, shadowOf(saved.contentIntent).savedIntent.dataString)
        assertEquals("Replay salvo", RecorderNotification.result(app, listOf(sampleVideos[1]), null).extra(Notification.EXTRA_TITLE))
        assertEquals(
            "Parou antes do primeiro quadro. Nada foi salvo.",
            RecorderNotification.result(app, emptyList(), Notice(NoticeCode.EMPTY_RECORDING)).extra(Notification.EXTRA_TEXT),
        )
    }

    @Test fun `gravacao em partes soma tudo e abre a lista`() {
        val parts = listOf(sampleVideos[0].copy(durationMs = 720_000), sampleVideos[0].copy(durationMs = 4_000))
        val saved = RecorderNotification.result(app, parts, null)
        assertTrue(saved.extra(Notification.EXTRA_TEXT)!!.startsWith("2 vídeos · 12:04"))
        assertEquals(emptyList<String>(), saved.titles())
        assertEquals(MainActivity.library(app).action, shadowOf(saved.contentIntent).savedIntent.action)
    }

    @Test fun `aviso de recuperacao nao ocupa a notificacao da partida`() {
        val live = session(RecorderState.Active(Rec.RECORDING, false), listOf(Notice(NoticeCode.RECOVERY_FAILED, "v")), 1_000)
        assertNull(live.extra(Notification.EXTRA_TEXT))
    }

    /** Toca no bloco com o gravador parado e devolve o pedido que ele abriu. */
    private fun request(tile: LumeTile, says: String): Intent {
        prepare(audio = false)
        tile.onStartListening()
        idle()
        assertEquals(Tile.STATE_INACTIVE, tile.qsTile.state)
        assertEquals(says, tile.qsTile.subtitle)
        // O Robolectric não simula o serviço do painel no Android 14+; este só anota o que foi aberto.
        var opened: PendingIntent? = null
        val panel = Class.forName("android.service.quicksettings.IQSService")
        val fake = Proxy.newProxyInstance(panel.classLoader, arrayOf(panel)) { _, method, args ->
            if (method.name == "startActivity") opened = args.filterIsInstance<PendingIntent>().single()
            if (method.returnType == Boolean::class.java) false else null
        }
        ReflectionHelpers.setField(TileService::class.java, tile, "mService", fake)
        tile.onClick()
        assertEquals(ConsentActivity::class.java.name, shadowOf(opened).savedIntent.component?.className)
        assertTrue(shadowOf(opened).isImmutable)
        tile.onStopListening()
        return shadowOf(opened).savedIntent
    }

    @Test fun `bloco do replay liga sem gravar e depois salva`() {
        val asked = request(Robolectric.setupService(ReplayTile::class.java), "Toque para ligar")
        assertFalse(asked.getBooleanExtra(ConsentActivity.EXTRA_RECORD, true))
        assertTrue("liga mesmo com o replay desligado nos ajustes", asked.getBooleanExtra(ConsentActivity.EXTRA_REPLAY, false))
        fun look(rec: Rec, replay: Boolean, saving: Boolean = false) = replayTileLook(RecorderState.Active(rec, replay, saving))
        assertEquals(TileLook(Tile.STATE_ACTIVE, R.drawable.ic_stat_replay, R.string.replay_tile_save), look(Rec.OFF, true))
        assertEquals(look(Rec.OFF, true), look(Rec.RECORDING, true))
        assertEquals(Tile.STATE_UNAVAILABLE, look(Rec.OFF, true, saving = true).state)
        assertEquals(R.string.replay_tile_off, look(Rec.RECORDING, false).text)
        assertEquals(Tile.STATE_UNAVAILABLE, replayTileLook(RecorderState.Starting(record = false, replay = true)).state)
    }

    @Test fun `bloco mostra o estado e abre o pedido`() {
        val asked = request(Robolectric.setupService(RecordTile::class.java), "Toque para gravar")
        assertTrue(asked.getBooleanExtra(ConsentActivity.EXTRA_RECORD, false))
        assertEquals(Tile.STATE_ACTIVE, tileLook(RecorderState.Active(Rec.PAUSED, false)).state)
        assertEquals(Tile.STATE_INACTIVE, tileLook(RecorderState.Active(Rec.OFF, true)).state)
        assertEquals(Tile.STATE_UNAVAILABLE, tileLook(RecorderState.Stopping).state)
    }

    @Test fun `tempo por extenso`() {
        assertEquals("1 hora 2 minutos 5 segundos", spokenTime(app, 3_725_000))
        assertEquals("0 segundo", spokenTime(app, 0))
        assertEquals("1:02:05", clock(3_725_000))
    }
}
