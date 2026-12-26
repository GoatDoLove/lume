package lume.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Soma o jogo e o microfone em blocos de [AAC_FRAMES], estéreo. Lê um bloco adiante para o limitador
 * começar a baixar antes do pico: enquanto a soma cabe em 16 bits o som sai intacto, e quando não cabe o
 * volume desce em rampa em vez de deformar a onda.
 */
class AudioMixer(
    private val game: AudioTimeline?,
    private val mic: AudioTimeline?,
    micVolume: Int,
    start: Long,
) {
    private val micGain = micVolume.coerceIn(0, 200) / 100f
    private var current = FloatArray(AAC_FRAMES * 2)
    private var next = FloatArray(AAC_FRAMES * 2)

    /** Posição do bloco que [take] vai entregar. */
    var position = start
        private set

    /** Maior valor do jogo no bloco lido por último, 0 a 32768. */
    var gamePeak = 0
        private set

    private var currentLimit = load(current, start)
    private var gain = currentLimit

    /** Até onde [take] precisa que as fontes já tenham chegado. */
    val needs get() = position + 2 * AAC_FRAMES

    /** Entrega o bloco de [position] e avança. */
    fun take(out: ShortArray) {
        val nextLimit = load(next, position + AAC_FRAMES)
        // Nas duas pontas o ganho respeita o limite deste bloco, logo também no meio.
        val target = min(min(currentLimit, nextLimit), gain + RELEASE)
        if (gain == 1f && target == 1f) {
            for (i in out.indices) out[i] = toPcm(current[i])
        } else {
            val step = (target - gain) / AAC_FRAMES
            for (f in 0 until AAC_FRAMES) {
                val g = gain + step * f
                out[2 * f] = toPcm(current[2 * f] * g)
                out[2 * f + 1] = toPcm(current[2 * f + 1] * g)
            }
        }
        gain = target
        currentLimit = nextLimit
        val used = current
        current = next
        next = used
        position += AAC_FRAMES
    }

    /** Lê o bloco em [at] e devolve o maior ganho com que ele cabe em 16 bits. */
    private fun load(into: FloatArray, at: Long): Float {
        into.fill(0f)
        gamePeak = game?.mixInto(into, at, AAC_FRAMES, 1f) ?: 0
        mic?.mixInto(into, at, AAC_FRAMES, micGain)
        var peak = 0f
        for (v in into) peak = max(peak, abs(v))
        return if (peak > 32768f) 32767f / peak else 1f
    }

    private companion object {
        /** De volta ao volume cheio em uns 300 ms. */
        const val RELEASE = AAC_FRAMES / (AUDIO_RATE * 0.3f)
    }
}

/**
 * Silêncio prolongado com histerese: liga depois de [silenceFrames] seguidos quase em zero e só desliga
 * com som de verdade por [soundFrames], para um estalo não ficar piscando o aviso.
 */
class AudioSilence(
    private val silenceFrames: Int = AUDIO_RATE * 20,
    private val soundFrames: Int = AUDIO_RATE / 20,
) {
    private var count = 0

    var silent = false
        private set

    fun update(peak: Int, frames: Int): Boolean {
        val towardsChange = if (silent) peak > LOUD else peak <= QUIET
        count = if (towardsChange) count + frames else 0
        if (count >= if (silent) soundFrames else silenceFrames) {
            silent = !silent
            count = 0
        }
        return silent
    }

    fun reset() {
        silent = false
        count = 0
    }

    private companion object {
        /** Perto de -72 dBFS: ruído de conversão, não som. */
        const val QUIET = 8

        /** Perto de -60 dBFS. */
        const val LOUD = 32
    }
}
