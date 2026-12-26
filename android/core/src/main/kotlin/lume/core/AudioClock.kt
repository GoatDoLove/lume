package lume.core

const val AUDIO_RATE = 48_000

/** Quadros por amostra AAC-LC. */
const val AAC_FRAMES = 1024

/**
 * Régua da sessão: posição em quadros de 48 kHz desde [originNs] (CLOCK_MONOTONIC). Todo tempo sai da
 * contagem de quadros, em inteiros; nada se acumula.
 */
class AudioRuler(private val originNs: Long) {
    fun frameAt(ns: Long): Long = Math.floorDiv((ns - originNs) * 6, 125_000L)

    fun ptsUs(frame: Long): Long = originNs / 1000 + Math.floorDiv(frame * 125, 6L)
}

/**
 * Descobre quando o primeiro quadro de cada bloco lido foi capturado. Prefere o par (quadro, instante) do
 * sistema; há aparelhos em que ele falha ou mente, e aí vale o instante da leitura, que logo após
 * esvaziar o buffer é o fim do bloco com erro de um período do hardware.
 */
class AudioClock(private val rate: Int = AUDIO_RATE) {
    private var bad = 0
    private var hasGood = false
    private var goodFrame = 0L
    private var goodNs = 0L

    /** Já desistiu do carimbo do sistema nesta abertura. */
    val fallback get() = bad >= MAX_BAD

    /** Nova abertura da fonte: a contagem de quadros recomeça. */
    fun reset() {
        bad = 0
        hasGood = false
    }

    /**
     * [firstFrame]: quadros lidos antes deste bloco. [nowNs]: logo após a leitura. [stampFrame] e
     * [stampNs]: carimbo do sistema, com [stamped] falso se ele falhou.
     */
    fun blockStart(firstFrame: Long, frames: Int, nowNs: Long, stamped: Boolean, stampFrame: Long, stampNs: Long): Long {
        if (!fallback) {
            if (stamped && plausible(firstFrame + frames, nowNs, stampFrame, stampNs)) {
                bad = 0
                hasGood = true
                goodFrame = stampFrame
                goodNs = stampNs
            } else {
                bad++
            }
            // Um carimbo ruim isolado não move nada: segue contando do último bom.
            if (hasGood && !fallback) return goodNs + ns(firstFrame - goodFrame)
        }
        return nowNs - ns(frames.toLong())
    }

    private fun plausible(endFrame: Long, nowNs: Long, stampFrame: Long, stampNs: Long): Boolean {
        // Ninguém leu som ainda não captado, e um carimbo parado no tempo não serve.
        if (stampNs > nowNs + FUTURE_NS || stampNs < nowNs - STALE_NS) return false
        val end = stampNs + ns(endFrame - stampFrame)
        return end <= nowNs + FUTURE_NS && end >= nowNs - STALE_NS
    }

    private fun ns(frames: Long) = frames * 1_000_000_000L / rate

    private companion object {
        const val MAX_BAD = 5
        const val FUTURE_NS = 10_000_000L
        const val STALE_NS = 500_000_000L
    }
}
