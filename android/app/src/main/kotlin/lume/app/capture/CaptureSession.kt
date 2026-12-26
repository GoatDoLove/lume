package lume.app.capture

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import lume.app.Recorder
import lume.app.audio.AudioEngine
import lume.app.storage.openOutput
import lume.core.Event
import lume.core.MediaOutput
import lume.core.Notice
import lume.core.NoticeCode
import lume.core.OutputListener
import lume.core.OutputStats
import lume.core.Settings
import lume.core.VideoPlan
import lume.core.describe

/**
 * Projeção, vídeo, som e saída de uma sessão. [open] e [close] demoram e rodam na thread de trabalho do
 * serviço, nessa ordem; o resto volta na hora e é chamado da principal.
 */
internal class CaptureSession(
    private val context: Context,
    private val consentCode: Int,
    private val consent: Intent,
    private val settings: Settings,
    replay: Boolean,
    private val listener: OutputListener,
    /** Na thread principal. Não é chamado quando nós mesmos paramos. */
    private val onProjectionStopped: () -> Unit,
) {
    private val wantedReplaySeconds = if (replay) settings.replaySeconds else 0

    /** Lidos também pela principal e pela thread de escrita. */
    @Volatile private var video: VideoEngine? = null
    @Volatile private var output: MediaOutput? = null
    private var projection: MediaProjection? = null
    private var audio: AudioEngine? = null
    private var reported: String? = null

    @Volatile var replaySeconds = 0
        private set
    val stats: OutputStats get() = output?.stats ?: OutputStats()

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() = onProjectionStopped()
    }

    /** Lança se não dá para gravar; quem chama ainda precisa de [close]. */
    fun open() {
        val projection = context.getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(consentCode, consent) ?: error("captura recusada pelo sistema")
        this.projection = projection
        // Antes da tela virtual: o Android 14 recusa a captura de quem não escuta o fim dela.
        projection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

        val video = VideoEngine(context, projection, settings, ::report) { Recorder.dispatch(Event.Abort(it)) }
        this.video = video
        val plan = video.prepare()
        val opened = openOutput(context, plan.bitrate, wantedReplaySeconds, listener)
        output = opened.output
        replaySeconds = opened.replaySeconds
        if (opened.replaySeconds < wantedReplaySeconds) {
            Recorder.tell(Notice(NoticeCode.REPLAY_SHORTENED, opened.replaySeconds.toString()))
        }
        video.start(opened.output)
        openAudio(projection, opened.output)
    }

    private fun openAudio(projection: MediaProjection, output: MediaOutput) {
        if (!settings.gameAudio && !settings.mic) return
        if (!canRecordAudio(context)) {
            if (settings.gameAudio) Recorder.tell(Notice(NoticeCode.GAME_AUDIO_UNAVAILABLE))
            if (settings.mic) Recorder.tell(Notice(NoticeCode.MIC_UNAVAILABLE))
            return
        }
        val engine = AudioEngine(
            context, projection, settings.gameAudio, settings.mic, settings.micVolume, output,
        ) { code, on -> if (on) Recorder.tell(Notice(code)) else Recorder.clear(code) }
        audio = engine
        try {
            // `false`: nenhuma fonte abriu, e cada uma já avisou.
            engine.start()
        } catch (e: Exception) {
            Log.e(TAG, "som não abriu", e)
            Recorder.tell(Notice(NoticeCode.AUDIO_FAILED, e.message.orEmpty()))
        }
    }

    /** Ao abrir e a cada giro; repete o aviso só se mudou algo. */
    private fun report(plan: VideoPlan) {
        val summary = "${plan.describe()} ${plan.encoder}"
        if (summary == reported) return
        reported = summary
        Log.i(TAG, "$summary ${plan.width}×${plan.height} ${plan.bitrate} b/s vbr=${plan.vbr}")
        if (plan.reduced) Recorder.tell(Notice(NoticeCode.VIDEO_REDUCED, plan.describe())) else Recorder.clear(NoticeCode.VIDEO_REDUCED)
        if (!plan.hardware) Recorder.tell(Notice(NoticeCode.SOFTWARE_ENCODER)) else Recorder.clear(NoticeCode.SOFTWARE_ENCODER)
    }

    fun beginRecording() = output?.beginRecording()
    fun pauseRecording() = output?.pauseRecording()
    fun resumeRecording() = output?.resumeRecording()
    fun endRecording() = output?.endRecording()
    fun saveReplay() = output?.saveReplay()
    fun suspendVideo(suspended: Boolean) = video?.suspend(suspended)
    fun requestKeyframe() = video?.requestKeyframe()

    /** Uma parte que falha ao fechar não impede as outras: o arquivo sempre é terminado. */
    fun close() {
        attempt("vídeo") { video?.stop() }
        attempt("som") { audio?.stop() }
        attempt("projeção") {
            projection?.unregisterCallback(projectionCallback)
            projection?.stop()
        }
        attempt("arquivo") { output?.close() }?.let {
            Recorder.tell(Notice(NoticeCode.STOP_WRITE_FAILED, it.message.orEmpty()))
        }
    }

    private inline fun attempt(what: String, action: () -> Unit): Exception? = try {
        action()
        null
    } catch (e: Exception) {
        Log.e(TAG, "$what não fechou bem", e)
        e
    }

    companion object {
        private const val TAG = "LumeSession"

        fun canRecordAudio(context: Context) =
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
}
