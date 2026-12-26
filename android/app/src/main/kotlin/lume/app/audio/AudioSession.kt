package lume.app.audio

import android.media.AudioTimestamp
import android.os.Process
import android.util.Log
import lume.core.AAC_FRAMES
import lume.core.AUDIO_RATE
import lume.core.AudioClock
import lume.core.AudioMixer
import lume.core.AudioRuler
import lume.core.AudioSilence
import lume.core.AudioTimeline
import lume.core.NoticeCode
import lume.core.SampleSink
import lume.core.TrackFormat
import lume.core.TrackKind
import java.nio.ByteBuffer

/**
 * Uma thread por fonte lê sem bloquear e põe o som na linha do tempo; outra mistura, codifica e entrega,
 * [LAG_FRAMES] atrás. Separadas porque abrir ou restaurar um AudioRecord pode travar por segundos, e o
 * buffer da captura do jogo só guarda dezenas de milissegundos.
 */
internal class AudioSession(
    game: PcmOpener?,
    mic: PcmOpener?,
    private val micVolume: Int,
    private val newEncoder: () -> AudioEncoder,
    private val sink: SampleSink,
    private val silence: AudioSilence = AudioSilence(),
    private val time: AudioTime = AudioTime.System,
    private val waits: AudioWaits = AudioWaits(),
    private val onCondition: (NoticeCode, Boolean) -> Unit,
) {
    private val originNs = time.now()
    private val ruler = AudioRuler(originNs)
    private val game = game?.let { Source("lume-som-jogo", it, 2, NoticeCode.GAME_AUDIO_UNAVAILABLE, mayBeQuiet = true) }
    private val mic = mic?.let { Source("lume-som-mic", it, 1, NoticeCode.MIC_UNAVAILABLE, mayBeQuiet = false) }
    private val sources = listOfNotNull(this.game, this.mic)
    private val mixer = Mixer()

    @Volatile
    private var stopNs = 0L

    @Volatile
    private var stopping = false

    /** Vira `true` se a thread de mixagem não respondeu e foi abandonada: o sink já pode ter fechado. */
    @Volatile
    private var detached = false

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val gate = Object()
    private var pending = sources.size
    private var opened = 0
    private var encoderFailed = false
    private var encoderReady = false

    /** O que [start] respondeu. Até lá o mixador não entrega nada: com `false` não pode haver faixa. */
    private var started: Boolean? = null

    fun start(): Boolean {
        if (sources.isEmpty()) return false
        sources.forEach { it.thread.start() }
        mixer.thread.start()
        val ok = synchronized(gate) {
            val deadline = System.nanoTime() + waits.openMs * MS
            while (!encoderFailed && !(encoderReady && opened > 0) && !(pending == 0 && opened == 0)) {
                val left = (deadline - System.nanoTime()) / MS
                if (left <= 0) break
                gate.wait(left)
            }
            // Ainda abrindo quando o prazo acabou: a faixa existe, em silêncio, e a fonte entra depois.
            (!encoderFailed && (opened > 0 || pending > 0)).also {
                started = it
                gate.notifyAll()
            }
        }
        if (!ok) stop()
        return ok
    }

    fun stop() {
        if (!stopping) {
            stopNs = time.now()
            stopping = true
        }
        sources.forEach { time.wake(it.thread) }
        time.wake(mixer.thread)
        // O mixador já espera as fontes; depois dele, uma fonte presa não merece mais que o prazo dela.
        if (!ended(mixer.thread, waits.stopMs)) detached = true
        sources.forEach { ended(it.thread, waits.sourceMs) }
    }

    private fun ended(thread: Thread, ms: Long): Boolean {
        thread.join(ms)
        if (thread.isAlive) Log.e(TAG, "${thread.name} presa no sistema; libera quando ele responder")
        return !thread.isAlive
    }

    private fun report(change: () -> Unit) = synchronized(gate) {
        change()
        gate.notifyAll()
    }

    /** Dorme até o prazo ou até [stop]. Acordar antes não faz mal a quem chama. */
    private fun pause(ms: Long) {
        if (!stopping) time.park(ms * MS)
    }

    private fun pauseFully(ms: Long) {
        val until = time.now() + ms * MS
        while (!stopping) {
            val left = until - time.now()
            if (left <= 0) return
            time.park(left)
        }
    }

    /** Um aviso que dura; só fala quando muda. */
    private inner class Condition(private val code: NoticeCode) {
        private var on = false
        fun set(value: Boolean) {
            if (on == value) return
            on = value
            onCondition(code, value)
        }
    }

    private inner class Source(
        name: String,
        private val opener: PcmOpener,
        private val channels: Int,
        unavailable: NoticeCode,
        /** Há aparelhos em que a captura do jogo não entrega nada enquanto nada toca. Microfone calado é defeito. */
        private val mayBeQuiet: Boolean,
    ) {
        val timeline = AudioTimeline(channels)
        val thread = time.thread(name, ::run)

        /** Aberta e com notícias recentes. */
        @Volatile
        var alive = false
            private set

        private val unavailable = Condition(unavailable)
        private val silenced = Condition(NoticeCode.MIC_SILENCED)
        private val clock = AudioClock()
        private val stamp = AudioTimestamp()

        private fun run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            var first = true
            var wait = RETRY_MS
            while (!stopping) {
                val input = try {
                    opener.open()
                } catch (e: Exception) {
                    Log.w(TAG, "${thread.name} não abriu", e)
                    null
                }
                // Antes de report: se nada abriu, start() encerra tudo em seguida e o aviso se perderia.
                if (input == null) unavailable.set(true)
                if (first) {
                    first = false
                    report {
                        pending--
                        if (input != null) opened++
                    }
                }
                val worked = input != null && serve(input)
                if (stopping) return
                if (worked) wait = RETRY_MS else unavailable.set(true)
                pauseFully(wait)
                if (!worked) wait = minOf(wait * 2, RETRY_MAX_MS)
            }
        }

        /** Lê até parar ou a captura morrer. `true` se ela chegou a funcionar. */
        private fun serve(input: PcmInput): Boolean {
            var worked = false
            try {
                input.use {
                    check(it.channels == channels)
                    pump(it) {
                        worked = true
                        alive = true
                        unavailable.set(false)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "${thread.name} falhou", e)
            }
            alive = false
            if (!stopping) silenced.set(false)
            return worked
        }

        private inline fun pump(input: PcmInput, onWorking: () -> Unit) {
            clock.reset()
            timeline.restart()
            val data = ShortArray(minOf(input.bufferFrames, MAX_READ) * channels)
            // Três leituras por buffer: a do jogo não pode transbordar, a do microfone pode ser mais calma.
            val pollMs = (input.bufferFrames * 1000L / AUDIO_RATE / 3).coerceIn(10, 40)
            var frames = 0L
            var working = false
            val openedNs = time.now()
            var heardNs = openedNs
            while (true) {
                // Lido antes da captura: depois do aviso de parada ainda há uma última leitura.
                val last = stopping
                val n = input.read(data)
                val now = time.now()
                if (n < 0) {
                    Log.w(TAG, "${thread.name}: leitura devolveu $n")
                    return
                }
                if (n > 0) {
                    val stamped = input.timestamp(stamp)
                    val at = clock.blockStart(frames, n, now, stamped, stamp.framePosition, stamp.nanoTime)
                    timeline.push(ruler.frameAt(at), data, n)
                    frames += n
                    heardNs = now
                } else if (!mayBeQuiet && now - heardNs > DEAF_MS * MS) {
                    Log.w(TAG, "${thread.name}: $DEAF_MS ms sem dados")
                    return
                }
                if (!working && (n > 0 || mayBeQuiet && now - openedNs > PROVEN_MS * MS)) {
                    working = true
                    onWorking()
                }
                silenced.set(input.silenced && !mayBeQuiet)
                if (last) return
                // Leitura cheia: pode haver mais esperando.
                pause(if (n * channels < data.size) pollMs else 1)
            }
        }
    }

    private inner class Mixer : AudioEncoder.Output {
        val thread = time.thread("lume-som-aac", ::run)
        private val failed = Condition(NoticeCode.AUDIO_FAILED)
        private val silent = Condition(NoticeCode.GAME_AUDIO_SILENT)
        private val pcm = ShortArray(AAC_FRAMES * 2)
        private val quiet = ByteBuffer.allocateDirect(SILENT_AAC.size).put(SILENT_AAC)
        private lateinit var mix: AudioMixer

        private var encoder: AudioEncoder? = null
        private var retryNs = 0L
        private var retryMs = RETRY_MS

        /** `true` se [pcm] já saiu do mixador e espera lugar no encoder. */
        private var held = false

        /** Posição do primeiro bloco dado a este encoder e quantas amostras ele já devolveu. */
        private var base = 0L
        private var returned = 0L
        private var delay = -1

        /** Posição da próxima amostra da faixa. */
        private var nextOut = 0L

        private fun run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            // Começa no passado: são só blocos de silêncio, e o formato da faixa sai em seguida em vez de
            // esperar o atraso do mixador.
            mix = AudioMixer(game?.timeline, mic?.timeline, micVolume, -LAG_FRAMES - 4 * AAC_FRAMES)
            open()
            report { if (encoder != null) encoderReady = true else encoderFailed = true }
            try {
                if (!synchronized(gate) { while (started == null) gate.wait(); started == true }) return
                while (!stopping) {
                    val behind = guarded { advance(ruler.frameAt(time.now()) - LAG_FRAMES) }
                    pause(if (behind) CATCH_UP_MS else TICK_MS)
                }
                guarded { finish(); false }
                // Se o fim falhou, a faixa ainda vai até onde o vídeo vai.
                if (delay >= 0) fillSilence(ruler.frameAt(stopNs))
            } finally {
                close()
            }
        }

        /** Falha do encoder não derruba a sessão: vira aviso, e a faixa segue em silêncio até ele voltar. */
        private inline fun guarded(work: () -> Boolean): Boolean = try {
            work()
        } catch (e: Exception) {
            Log.e(TAG, "encoder de áudio falhou", e)
            close()
            fail()
            false
        }

        private fun open() {
            try {
                encoder = newEncoder()
                base = mix.position - if (held) AAC_FRAMES else 0
                returned = 0
            } catch (e: Exception) {
                Log.e(TAG, "encoder de áudio não abriu", e)
                fail()
            }
        }

        private fun fail() {
            failed.set(true)
            retryNs = time.now() + retryMs * MS
            retryMs = minOf(retryMs * 2, RETRY_MAX_MS)
        }

        private fun close() {
            val old = encoder ?: return
            encoder = null
            try {
                old.release()
            } catch (e: Exception) {
                Log.w(TAG, "encoder de áudio não liberou", e)
            }
        }

        /** Codifica tudo o que já deveria ter chegado até [due]. `true` se ficou trabalho para trás. */
        private fun advance(due: Long): Boolean {
            if (encoder == null && time.now() >= retryNs) open()
            while (held || mix.needs <= due) {
                if (!held) take()
                val encoder = encoder
                if (encoder == null) {
                    held = false
                    // Sem formato ainda não há faixa para preencher.
                    if (delay >= 0) fillSilence(mix.position - delay)
                    continue
                }
                if (!encoder.feed(pcm, ruler.ptsUs(mix.position - AAC_FRAMES))) {
                    // Mais atraso que isto e o som das fontes seria sobrescrito antes de lido: a faixa ficaria muda
                    // sem ninguém saber. Trocar o encoder avisa, põe silêncio no buraco e volta ao presente.
                    check(due - mix.needs < MAX_BEHIND) { "encoder parado ou lento demais" }
                    encoder.drain(0, this)
                    return true
                }
                held = false
            }
            encoder?.drain(0, this)
            return false
        }

        private fun take() {
            mix.take(pcm)
            held = true
            if (game?.alive == true) silence.update(mix.gamePeak, AAC_FRAMES) else silence.reset()
            silent.set(silence.silent)
        }

        private fun finish() {
            // A última leitura das fontes vem depois do aviso de parada.
            sources.forEach { it.thread.join(waits.sourceMs) }
            val end = ruler.frameAt(stopNs)
            val deadline = time.now() + DRAIN_MS * MS
            while (advance(end + 2 * AAC_FRAMES - 1)) { // Só blocos que começam antes da parada.
                check(time.now() < deadline) { "encoder não escoou o fim" }
                time.park(CATCH_UP_MS * MS)
            }
            val encoder = encoder ?: return
            var ended = false
            while (true) {
                if (!ended) ended = encoder.end()
                if (encoder.drain(5_000, this)) return
                check(time.now() < deadline) { "encoder não terminou" }
            }
        }

        override fun onConfig(config: ByteArray, delay: Int) {
            if (this.delay >= 0) return // Encoder reaberto: mesma faixa, mesma grade de tempo.
            this.delay = delay
            nextOut = base - delay
            if (!detached) sink.onFormat(TrackFormat.Audio(AUDIO_RATE, 2, AAC_BITRATE, config))
        }

        override fun onFrame(data: ByteBuffer) {
            val at = base + returned * AAC_FRAMES - delay
            returned++
            fillSilence(at)
            if (at < nextOut) return // O silêncio já ocupou este lugar.
            emit(data)
            failed.set(false)
            retryMs = RETRY_MS
        }

        /** Completa a faixa até [until] com quadros de silêncio prontos: ela nunca tem buraco. */
        private fun fillSilence(until: Long) {
            while (nextOut < until) {
                quiet.clear()
                emit(quiet)
            }
        }

        private fun emit(data: ByteBuffer) {
            if (!detached) sink.onSample(TrackKind.AUDIO, data, ruler.ptsUs(nextOut), true)
            nextOut += AAC_FRAMES
        }
    }

    internal companion object {
        private const val MS = 1_000_000L

        /** O mixador anda 200 ms atrás, para blocos atrasados chegarem e buracos se confirmarem. */
        const val LAG_FRAMES = AUDIO_RATE / 5L

        /** Dois quadros AAC por passada. */
        private const val TICK_MS = 40L
        private const val CATCH_UP_MS = 5L
        private const val MAX_READ = 1 shl 14

        private const val DRAIN_MS = 2_000L

        /** Um segundo. Com [LAG_FRAMES], cabe na [AudioTimeline], que guarda 1,36 s. */
        private const val MAX_BEHIND = AUDIO_RATE

        private const val RETRY_MS = 250L
        private const val RETRY_MAX_MS = 10_000L

        /** Microfone aberto que não entrega nada por este tempo é reaberto. */
        private const val DEAF_MS = 3_000L

        /** Captura do jogo aberta há este tempo sem erro conta como funcionando, mesmo calada. */
        private const val PROVEN_MS = 1_000L

        /** Um quadro AAC-LC estéreo de silêncio digital (`raw_data_block` com os dois canais vazios). */
        val SILENT_AAC = byteArrayOf(0x21, 0x10, 0x04, 0x60, 0x8c.toByte(), 0x1c)
    }
}
