package lume.app.capture

import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import lume.app.Recorder
import lume.app.SettingsStore
import lume.app.ui.RecorderNotification
import lume.core.Effect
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Serviço em primeiro plano, dono da sessão: projeção, vídeo, som e saída. */
class CaptureService : Service() {
    private val main = Handler(Looper.getMainLooper())

    /** Abrir e fechar levam centenas de milissegundos; uma thread só mantém a ordem. */
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "lume-sessao") }

    /** Vive de [begin] a [finish]. */
    private var scope: CoroutineScope? = null
    private var session: CaptureSession? = null
    private var screenOff: BroadcastReceiver? = null
    private var lastStartId = 0

    // Para a notificação de resultado.
    private val savedRecording = ArrayList<SavedVideo>()
    private val savedReplay = ArrayList<SavedVideo>()
    private var endProblem: Notice? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val action = intent?.action
        if (action == ACTION_OPEN) {
            if (scope == null) begin(intent) else repeated()
        } else {
            EVENTS[action]?.let(Recorder::dispatch)
            // Botão de uma notificação antiga, sem sessão.
            if (scope == null) stopSelf(startId)
        }
        // Recriado pelo sistema não haveria permissão de captura para continuar.
        return START_NOT_STICKY
    }

    /** A sessão que existe continua, mas cada startForegroundService exige um startForeground. */
    private fun repeated() {
        try {
            enterForeground(SettingsStore.get(this).settings.value)
        } catch (e: RuntimeException) {
            Log.e(TAG, "início repetido", e)
        }
    }

    private fun begin(intent: Intent) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { this.scope = it }
        Recorder.performer = ::perform
        var settings = SettingsStore.get(this).settings.value
        // startForeground tem prazo e vem antes de tudo, até de desistir.
        try {
            if (!enterForeground(settings)) settings = settings.copy(mic = false)
        } catch (e: RuntimeException) {
            // SecurityException, ForegroundServiceStartNotAllowedException e parentes.
            Log.e(TAG, "sem primeiro plano", e)
            return failStart(e)
        }
        // Cancelado antes de o serviço subir.
        val starting = Recorder.state.value as? RecorderState.Starting ?: return finish()

        registerScreenOff()
        scope.launch { keepNotification() }
        scope.launch { measure() }
        val session = CaptureSession(
            context = this,
            consentCode = intent.getIntExtra(EXTRA_CODE, 0),
            consent = consentFrom(intent) ?: return failStart(IllegalStateException("sem permissão de captura")),
            settings = settings,
            replay = starting.replay,
            listener = outputListener,
            onProjectionStopped = { Recorder.dispatch(Event.Abort(Notice(stopReason()))) },
        )
        this.session = session
        worker.execute {
            try {
                session.open()
                Recorder.dispatch(Event.Started)
            } catch (e: Exception) {
                Log.e(TAG, "sessão não abriu", e)
                failStart(e)
            }
        }
    }

    /** A máquina de estados responde com CloseSession, que libera o que chegou a abrir. */
    private fun failStart(e: Exception) {
        val code = if (e is NoEncoderException) NoticeCode.START_NO_ENCODER else NoticeCode.START_FAILED
        Recorder.dispatch(Event.StartFailed(Notice(code, e.message.orEmpty())))
    }

    /** Devolve `false` se o microfone pedido não pode ser usado. Lança se nem a captura pode. */
    private fun enterForeground(settings: Settings): Boolean {
        RecorderNotification.createChannels(this)
        val notification = notification(Recorder.state.value, Recorder.notices.value, settings.replaySeconds)
        val capture = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        // No Android 11 e 12 o som do jogo conta como microfone, e sem este tipo ele emudece se for reaberto
        // com o app fora da tela. Depois disso, é parte da projeção.
        val gameNeedsMic = settings.gameAudio && Build.VERSION.SDK_INT <= Build.VERSION_CODES.S
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && (settings.mic || gameNeedsMic) && CaptureSession.canRecordAudio(this)) {
            try {
                startForeground(
                    RecorderNotification.SESSION_ID, notification,
                    capture or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
                return true
            } catch (e: SecurityException) {
                // O microfone exige o app visível neste instante; a captura não.
                Log.w(TAG, "sem microfone em segundo plano", e)
                if (settings.mic) Recorder.tell(Notice(NoticeCode.MIC_UNAVAILABLE))
                startForeground(RecorderNotification.SESSION_ID, notification, capture)
                return false
            }
        }
        startForeground(RecorderNotification.SESSION_ID, notification, capture)
        return true
    }

    private fun perform(effect: Effect) {
        val session = session
        when (effect) {
            Effect.BeginRecording -> session?.beginRecording()
            Effect.PauseRecording -> session?.pauseRecording()
            Effect.ResumeRecording -> session?.resumeRecording()
            Effect.EndRecording -> session?.endRecording()
            Effect.SaveReplay -> session?.saveReplay()
            is Effect.SuspendVideo -> session?.suspendVideo(effect.suspended)
            Effect.CloseSession -> close(session)
            // Recorder resolve estes sozinho.
            is Effect.OpenSession, is Effect.Tell -> Unit
        }
    }

    private fun close(session: CaptureSession?) {
        // O sistema pode travar ao publicar. O app não fica preso em "salvando": o que faltar é recuperado depois.
        val stuck = Runnable {
            if (this.session !== session) return@Runnable
            Log.e(TAG, "a sessão não fechou no prazo")
            Recorder.tell(Notice(NoticeCode.STOP_WRITE_FAILED, "o sistema não respondeu"))
            finish()
        }
        main.postDelayed(stuck, STUCK_MS)
        worker.execute {
            session?.close()
            main.post {
                main.removeCallbacks(stuck)
                if (this.session === session) finish()
            }
        }
    }

    /** Tudo fechado e publicado. */
    private fun finish() {
        val scope = scope ?: return
        scope.cancel()
        this.scope = null
        unregisterScreenOff()
        session = null
        Recorder.dispatch(Event.Closed)
        Recorder.performer = null
        Recorder.stats.value = OutputStats()
        val reason = Recorder.notices.value.findLast { it.code.stop || it.code in START_PROBLEMS } ?: endProblem
        for (code in NoticeCode.entries) if (code.ongoing) Recorder.clear(code)
        stopForeground(STOP_FOREGROUND_REMOVE)
        publishResult(savedRecording, reason)
        savedRecording.clear()
        savedReplay.clear()
        endProblem = null
        // Com o id: um início que chegou agora mantém o serviço vivo.
        stopSelf(lastStartId)
    }

    override fun onDestroy() {
        if (scope != null) {
            // O sistema derrubou o serviço no meio: ainda dá tempo de terminar o arquivo.
            Recorder.dispatch(Event.Abort(Notice(NoticeCode.STOP_BY_SYSTEM)))
            worker.shutdown()
            if (!worker.awaitTermination(CLOSE_TIMEOUT_S, TimeUnit.SECONDS)) {
                Log.e(TAG, "o arquivo não fechou a tempo; será recuperado na próxima abertura")
            }
        }
        worker.shutdown()
        unregisterScreenOff()
        super.onDestroy()
    }

    private val outputListener = object : OutputListener {
        override fun onKeyframeNeeded() {
            session?.requestKeyframe()
        }

        override fun onSaved(video: SavedVideo) {
            main.post {
                Recorder.saved(video)
                (if (video.kind == VideoKind.REPLAY) savedReplay else savedRecording) += video
            }
        }

        override fun onRecordingEnded(problem: Notice?) {
            main.post {
                Recorder.dispatch(Event.RecordingEnded(problem))
                if (savedRecording.isNotEmpty()) Recorder.tell(Notice(NoticeCode.RECORDING_SAVED))
                // Encerrando, o resultado sai uma vez só, em finish(), com o motivo do fim.
                if (Recorder.state.value is RecorderState.Active) {
                    publishResult(savedRecording, problem)
                    savedRecording.clear()
                } else {
                    endProblem = problem
                }
            }
        }

        override fun onReplayEnded(problem: Notice?) {
            main.post {
                Recorder.dispatch(Event.ReplayEnded(problem))
                publishResult(savedReplay, problem)
                savedReplay.clear()
            }
        }

        override fun onFailure(problem: Notice) = Recorder.dispatch(Event.Abort(problem))
    }

    private fun publishResult(saved: List<SavedVideo>, notice: Notice?) {
        if (saved.isEmpty() && notice == null) return
        getSystemService(NotificationManager::class.java)
            .notify(RecorderNotification.RESULT_ID, RecorderNotification.result(this, saved, notice))
    }

    /** Só quando estado ou avisos mudam: quem anda por segundo é o cronômetro do próprio sistema. */
    private suspend fun keepNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        combine(Recorder.state, Recorder.notices, ::Pair).collect { (state, notices) ->
            manager.notify(RecorderNotification.SESSION_ID, notification(state, notices, session?.replaySeconds ?: 0))
        }
    }

    private fun notification(state: RecorderState, notices: List<Notice>, replaySeconds: Int) = run {
        val recordedUs = session?.stats?.recordedUs ?: 0
        val running = (state as? RecorderState.Active)?.rec == Rec.RECORDING
        val startedAtMs = if (running) System.currentTimeMillis() - recordedUs / 1000 else null
        RecorderNotification.session(this, state, notices, startedAtMs, recordedUs, replaySeconds)
    }

    /** Uma vez por segundo, e só com alguém olhando. */
    private suspend fun measure() {
        Recorder.stats.subscriptionCount.map { it > 0 }.distinctUntilChanged().collectLatest { watched ->
            while (watched) {
                session?.let { Recorder.stats.value = it.stats }
                delay(1_000)
            }
        }
    }

    private fun registerScreenOff() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                Recorder.dispatch(Event.Abort(Notice(NoticeCode.STOP_SCREEN_LOCKED)))
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
        screenOff = receiver
    }

    private fun unregisterScreenOff() {
        screenOff?.let(::unregisterReceiver)
        screenOff = null
    }

    /** Do Android 15 em diante o próprio sistema encerra a captura ao bloquear, às vezes antes do aviso de tela apagada. */
    private fun stopReason(): NoticeCode {
        val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val awake = getSystemService(PowerManager::class.java).isInteractive
        return if (locked || !awake) NoticeCode.STOP_SCREEN_LOCKED else NoticeCode.STOP_BY_SYSTEM
    }

    companion object {
        const val ACTION_RECORD = "lume.RECORD"
        const val ACTION_PAUSE = "lume.PAUSE"
        const val ACTION_RESUME = "lume.RESUME"
        const val ACTION_STOP = "lume.STOP"
        const val ACTION_END = "lume.END"
        const val ACTION_SAVE_REPLAY = "lume.SAVE_REPLAY"

        private const val ACTION_OPEN = "lume.OPEN"
        private const val EXTRA_CODE = "code"
        private const val EXTRA_CONSENT = "consent"
        private const val CLOSE_TIMEOUT_S = 5L
        private const val STUCK_MS = 60_000L
        private const val TAG = "LumeService"

        private val EVENTS = mapOf(
            ACTION_RECORD to Event.Record,
            ACTION_PAUSE to Event.Pause,
            ACTION_RESUME to Event.Resume,
            ACTION_STOP to Event.StopRecording,
            ACTION_END to Event.End,
            ACTION_SAVE_REPLAY to Event.SaveReplay,
        )
        private val START_PROBLEMS = setOf(NoticeCode.START_FAILED, NoticeCode.START_NO_ENCODER)

        /** Para os botões da notificação: `PendingIntent.getService(action(...))`. */
        fun action(context: Context, action: String) = Intent(context, CaptureService::class.java).setAction(action)

        /** Gravação e replay vêm do estado do [Recorder] quando o serviço sobe. Uma recusa vira StartFailed. */
        fun open(context: Context, resultCode: Int, data: Intent) {
            try {
                context.startForegroundService(
                    action(context, ACTION_OPEN).putExtra(EXTRA_CODE, resultCode).putExtra(EXTRA_CONSENT, data),
                )
            } catch (e: RuntimeException) {
                // ForegroundServiceStartNotAllowedException (IllegalStateException) ou SecurityException.
                Log.e(TAG, "serviço recusado", e)
                Recorder.dispatch(Event.StartFailed(Notice(NoticeCode.START_FAILED, e.message.orEmpty())))
            }
        }

        private fun consentFrom(intent: Intent): Intent? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_CONSENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_CONSENT)
            }
    }
}
