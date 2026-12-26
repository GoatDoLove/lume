package lume.app.capture

import android.content.Context
import android.media.MediaCodec
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.util.Size
import lume.core.EncoderCaps
import lume.core.Notice
import lume.core.NoticeCode
import lume.core.Orientation
import lume.core.SampleSink
import lume.core.Settings
import lume.core.TrackFormat
import lume.core.TrackKind
import lume.core.VideoColor
import lume.core.VideoPlan
import lume.core.planVideo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.max

class NoEncoderException(cause: Exception?) : Exception("nenhum encoder de vídeo serve", cause)

/**
 * MediaProjection → VirtualDisplay → Surface do MediaCodec. Nenhum pixel passa pelo app.
 *
 * Tudo acontece em uma thread só, a dos callbacks do encoder. Quando a tela gira, um encoder novo assume
 * a tela virtual e o antigo (`retiring`) é drenado; até lá o que o novo produz fica retido, para a saída
 * receber as partes em ordem. Só há uma troca por vez: girar durante ela é resolvido ao final.
 */
class VideoEngine internal constructor(
    private val settings: Settings,
    private val platform: VideoPlatform,
    /** A cada encoder aberto, na thread do vídeo. */
    private val onPlan: (VideoPlan) -> Unit,
    /** Encoder falhou de vez. Chamado uma vez, na thread do vídeo. */
    private val onFailure: (Notice) -> Unit,
) {
    constructor(
        context: Context,
        projection: MediaProjection,
        settings: Settings,
        onPlan: (VideoPlan) -> Unit,
        onFailure: (Notice) -> Unit,
    ) : this(settings, AndroidVideoPlatform(context, projection), onPlan, onFailure)

    private val thread = HandlerThread("lume-video", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    internal val handler = Handler(thread.looper)

    // Daqui para baixo, só na thread do vídeo.
    private var usable = emptyList<EncoderCaps>()
    private var sink: SampleSink? = null
    private var screen: VideoScreen? = null
    private var watch: AutoCloseable? = null
    private var current: Running? = null
    private var retiring: Running? = null
    private var source = Size(0, 0)
    private var content: Size? = null
    private var suspended = false
    private var failed = false
    private var stopped: CountDownLatch? = null
    private var openedAtMs = 0L
    private var lastPtsUs = Long.MIN_VALUE
    private var floorPtsUs = Long.MIN_VALUE
    private var awaitingKeyframe = false
    private var redraws = 0

    private val redraw = Runnable(::redrawScreen)
    private val reattach = Runnable {
        current?.let { screen?.attach(it.encoder) }
        handler.removeCallbacks(redraw)
        if (awaitingKeyframe) handler.postDelayed(redraw, KEYFRAME_WAIT_MS)
    }
    private val followScreen = Runnable(::follow)
    private val drainTimeout = Runnable {
        retiring?.let {
            Log.w(TAG, "${it.plan.encoder} não terminou no prazo")
            retired(it)
        }
    }

    /** Abre o encoder, sem capturar ainda. Lança [NoEncoderException] se nenhum serve. */
    fun prepare(): VideoPlan = onThread {
        usable = platform.encoders()
        source = platform.screenSize()
        open(usable).also { current = it }.plan
    }

    /** Depois de [prepare]. Cria a tela virtual e passa a entregar quadros. */
    fun start(sink: SampleSink) = onThread {
        val run = current ?: throw NoEncoderException(null)
        // Antes da tela virtual: o primeiro tamanho do app capturado chega assim que ela existe.
        if (settings.orientation == Orientation.AUTO) watch = platform.watch(handler, ::screenChanged)
        screen = platform.createScreen(run.plan.width, run.plan.height, run.encoder, handler)
        this.sink = sink
        run.flush()
        // Pode ter girado entre abrir o encoder e agora.
        if (watch != null) screenChanged(null)
    }

    /** De qualquer thread. Durante uma troca vale para o encoder que assume, que já está iniciado. */
    fun requestKeyframe() {
        handler.post {
            current?.control { requestKeyframe() }
            expectKeyframe()
        }
    }

    fun suspend(suspended: Boolean) {
        handler.post {
            this.suspended = suspended
            // Sem Surface o sistema nem compõe a tela virtual: a pausa alivia também a placa de vídeo do jogo.
            if (suspended) {
                forgetKeyframe()
                screen?.detach()
            }
            // Ao voltar, o Android pode reenviar o último quadro de antes da pausa, com o tempo de lá.
            if (!suspended) floorPtsUs = System.nanoTime() / 1000
            current?.control {
                suspend(suspended)
                if (!suspended) requestKeyframe()
            }
            if (!suspended) {
                current?.let { screen?.attach(it.encoder) }
                expectKeyframe()
            }
        }
    }

    /** Com a tela parada o encoder não recebe quadro nenhum, e o pedido esperaria a próxima mudança. */
    private fun expectKeyframe() {
        // Um pedido no meio de outro aproveita as tentativas dele.
        if (awaitingKeyframe || suspended || sink == null || current == null || retiring != null) return
        awaitingKeyframe = true
        redraws = 0
        handler.postDelayed(redraw, KEYFRAME_WAIT_MS)
    }

    /**
     * Força um quadro novo: ao ganhar uma Surface, o SurfaceFlinger recria a tela virtual e a compõe inteira.
     * Reatribuir a mesma é ignorado (ele compara o binder), por isso o `null` antes; e o intervalo, porque
     * as duas mudanças juntas no mesmo ciclo dele se anulariam.
     */
    private fun redrawScreen() {
        if (suspended || redraws == MAX_REDRAWS) return forgetKeyframe()
        redraws++
        screen?.detach()
        handler.postDelayed(reattach, DETACH_MS * redraws)
    }

    /** Desiste do pedido. Numa troca de encoder, o próximo já começa com quadro-chave e religa a tela. */
    private fun forgetKeyframe() {
        awaitingKeyframe = false
        handler.removeCallbacks(redraw)
        handler.removeCallbacks(reattach)
    }

    /** Entrega os últimos quadros e libera tudo. Pode ser chamado em qualquer situação; não na thread principal. */
    fun stop() {
        val done = CountDownLatch(1)
        val posted = handler.post {
            if (stopped == null) {
                stopped = done
                handler.removeCallbacks(followScreen)
                forgetKeyframe()
                watch?.close()
                advanceStop()
            } else {
                done.countDown()
            }
        }
        if (posted && !done.await(STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) Log.e(TAG, "o encoder travou ao fechar")
        thread.quitSafely()
    }

    private fun advanceStop() {
        if (retiring != null) return
        val last = current
        if (last != null && sink != null) last.flush()
        // flush() pode ter descoberto que o encoder caiu; então não há o que drenar.
        val drain = current != null && sink != null
        current = null
        if (last != null && drain) {
            retire(last)
        } else {
            if (sink == null) last?.encoder?.close()
            screen?.release()
            screen = null
            stopped?.countDown()
        }
    }

    private fun screenChanged(newContent: Size?) {
        if (newContent != null) content = newContent
        // O Android avisa também de brilho e taxa de atualização; e espera assentar para não abrir um
        // arquivo por quarto de volta.
        if (captureSize(platform.screenSize(), content) != source && !handler.hasCallbacks(followScreen)) {
            handler.postDelayed(followScreen, SETTLE_MS)
        }
    }

    private fun follow() {
        val run = current
        if (stopped != null || failed || run == null || retiring != null) return
        val size = captureSize(platform.screenSize(), content)
        if (size == source) return
        source = size
        val plan = planVideo(settings, size.width, size.height, usable)
        // Sem encoder para o tamanho novo, segue no atual, com barras.
        if (plan == null || (plan.width == run.plan.width && plan.height == run.plan.height)) return
        forgetKeyframe()
        val next = try {
            open(usable.filter { it.name == run.plan.encoder })
        } catch (e: NoEncoderException) {
            // Há aparelho que não abre dois ao mesmo tempo: fecha este primeiro e abre o outro depois.
            Log.w(TAG, "sem um segundo encoder; troca em sequência", e)
            null
        }
        current = next
        retire(run)
        if (next != null && next === current) show(next)
    }

    private fun show(run: Running) {
        screen?.switchTo(run.plan.width, run.plan.height, run.encoder)
        if (suspended) screen?.detach()
    }

    /** Tenta os [encoders] na ordem do plano até um aceitar a configuração. */
    private fun open(encoders: List<EncoderCaps>): Running {
        var left = encoders
        var refusal: Exception? = null
        while (true) {
            val plan = planVideo(settings, source.width, source.height, left) ?: throw NoEncoderException(refusal)
            val run = Running(plan)
            try {
                run.encoder = platform.openEncoder(plan, handler, run)
            } catch (e: Exception) {
                Log.w(TAG, "${plan.encoder} não abriu", e)
                refusal = e
                left = left.filter { it.name != plan.encoder }
                continue
            }
            openedAtMs = SystemClock.elapsedRealtime()
            if (suspended) run.control { suspend(true) }
            onPlan(plan)
            return run
        }
    }

    /** Pede o fim do encoder antigo; [retired] é chamado quando sai o último quadro, ou no prazo. */
    private fun retire(run: Running) {
        retiring = run
        handler.postDelayed(drainTimeout, if (stopped != null) LAST_DRAIN_MS else DRAIN_MS)
        run.control { signalEnd() }
    }

    private fun retired(run: Running) {
        handler.removeCallbacks(drainTimeout)
        retiring = null
        run.encoder.close()
        when {
            stopped != null -> advanceStop()
            current == null -> reopen()
            else -> {
                current?.flush()
                follow()
            }
        }
    }

    private fun reopen() {
        if (failed) return
        try {
            source = captureSize(platform.screenSize(), content)
            val run = open(usable)
            current = run
            show(run)
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun broken(run: Running, error: Exception) {
        if (run !== current && run !== retiring) return
        Log.w(TAG, "${run.plan.encoder} falhou", error)
        if (run === retiring) return retired(run)
        current = null
        forgetKeyframe()
        run.encoder.close()
        if (stopped != null) return
        if (sink == null) return fail(error)
        // Aceitou a configuração e falhou logo: este não serve, tenta outro. Senão foi um tropeço (outro app
        // tomou o encoder, por exemplo), e o mesmo volta a abrir.
        if (SystemClock.elapsedRealtime() - openedAtMs < EARLY_FAILURE_MS) {
            usable = usable.filter { it.name != run.plan.encoder }
        }
        if (retiring == null) reopen()
    }

    private fun fail(error: Exception) {
        if (failed) return
        failed = true
        Log.e(TAG, "vídeo parou", error)
        onFailure(Notice(NoticeCode.STOP_VIDEO_FAILED, error.message.orEmpty()))
    }

    private fun <T> onThread(block: () -> T): T {
        val task = FutureTask(block)
        check(handler.post(task)) { "vídeo já encerrado" }
        try {
            return task.get(OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            throw IllegalStateException("o encoder travou ao abrir", e)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    private inner class Running(val plan: VideoPlan) : EncoderEvents {
        lateinit var encoder: VideoEncoder
        private var config: ByteArray? = null
        private var color = VideoColor.BT709
        private var announced = false
        private val held = ArrayDeque<Pair<Int, MediaCodec.BufferInfo>>()

        private val holding get() = sink == null || (this === current && retiring != null)
        private val dead get() = this !== current && this !== retiring

        override fun onConfig(config: ByteArray, color: VideoColor) {
            // Depois de anunciada, só a cor não justifica fechar a parte e abrir outra.
            if (!announced) this.color = color
            if (dead || config.contentEquals(this.config)) return
            this.config = config
            this.color = color
            announced = false
            if (!holding) announce()
        }

        override fun onOutput(index: Int, info: MediaCodec.BufferInfo) {
            when {
                dead -> return
                holding -> held.addLast(index to info)
                else -> deliver(index, info)
            }
        }

        override fun onError(error: Exception) = broken(this, error)

        /** Entrega o que ficou retido. */
        fun flush() {
            if (config != null && !announced) announce()
            while (true) {
                if (dead) return
                val (index, info) = held.removeFirstOrNull() ?: return
                deliver(index, info)
            }
        }

        inline fun control(action: VideoEncoder.() -> Unit) {
            try {
                encoder.action()
            } catch (e: IllegalStateException) {
                // O encoder caiu e o aviso dele ainda está na fila.
                broken(this, e)
            }
        }

        private fun announce() {
            val config = config ?: return
            announced = true
            sink?.onFormat(TrackFormat.Video(plan.codec, plan.width, plan.height, plan.fps, config, color))
        }

        private fun deliver(index: Int, info: MediaCodec.BufferInfo) {
            // Alguns encoders só mandam a configuração como amostra.
            val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (info.size > 0 && (!isConfig || config == null)) {
                val data = try {
                    encoder.buffer(index)
                } catch (e: IllegalStateException) {
                    return broken(this, e)
                }
                data.limit(info.offset + info.size).position(info.offset)
                if (isConfig) {
                    onConfig(ByteArray(info.size).also(data::get), color)
                } else if (!announced) {
                    return broken(this, IllegalStateException("${plan.encoder} não informou a configuração"))
                } else {
                    // Empate acontece em quadro repetido; recuo, só na volta da pausa.
                    lastPtsUs = max(max(info.presentationTimeUs, floorPtsUs), lastPtsUs + 1)
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    if (key && awaitingKeyframe) {
                        // [reattach], se pendente, continua: é ele que religa a tela.
                        awaitingKeyframe = false
                        handler.removeCallbacks(redraw)
                    }
                    sink?.onSample(TrackKind.VIDEO, data, lastPtsUs, key)
                }
            }
            control { release(index) }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 && this === retiring) retired(this)
        }
    }

    private companion object {
        const val TAG = "LumeVideo"
        const val SETTLE_MS = 250L
        const val DRAIN_MS = 500L
        /** No fim ninguém espera pelo próximo encoder: um aparelho lento pode entregar os últimos quadros. */
        const val LAST_DRAIN_MS = 1_500L
        const val KEYFRAME_WAIT_MS = 150L
        const val DETACH_MS = 50L
        const val MAX_REDRAWS = 2
        const val OPEN_TIMEOUT_MS = 10_000L
        const val STOP_TIMEOUT_MS = 3_000L
        const val EARLY_FAILURE_MS = 10_000L
    }
}

/**
 * O que está sendo capturado. Na captura de um app só, o tamanho dele; na tela inteira, o da própria tela,
 * porque o aviso de conteúdo pode chegar depois do giro ou nem chegar.
 */
internal fun captureSize(screen: Size, content: Size?): Size {
    val whole = content == null || content == screen || (content.width == screen.height && content.height == screen.width)
    return if (whole) screen else content
}
