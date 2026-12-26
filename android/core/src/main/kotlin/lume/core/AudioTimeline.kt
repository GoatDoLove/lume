package lume.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Transforma blocos de uma fonte, cada um com o instante em que foi captado, em um fluxo contínuo na
 * régua da sessão. A fonte escreve de uma thread e o mixador lê de outra, um pouco atrás.
 *
 * O relógio de cada fonte difere do relógio do sistema. A diferença é filtrada e corrigida um quadro
 * por bloco, esticando ou encolhendo o bloco inteiro por interpolação: não há emenda, logo não há estalo.
 * Buraco de verdade vira silêncio no lugar certo. Nada é alocado depois da construção.
 *
 * [capacity] em quadros, potência de 2.
 */
class AudioTimeline(private val channels: Int, private val capacity: Int = 1 shl 16) {
    private val ring = ShortArray(capacity * channels)
    private val mask = (capacity - 1).toLong()

    /** O que existe está em [valid, end); o resto é silêncio. Índice no anel = posição and mask. */
    private var valid = 0L
    internal var end = 0L
        private set
    private var readTo = Long.MIN_VALUE

    private var placed = false
    private var error = 0.0
    private var suspectAt = 0L
    private var suspects = 0
    private var suspectBy = 0L

    /** Os dois últimos quadros aceitos, para interpolar através da borda do bloco. */
    private val before = ShortArray(2 * channels)

    /** Buracos e sobreposições corrigidos. */
    @get:Synchronized
    var jumps = 0
        private set

    init {
        require(channels in 1..2 && Integer.bitCount(capacity) == 1)
    }

    /** A fonte foi reaberta: o próximo bloco vale pelo seu instante, sem comparar com o anterior. */
    @Synchronized
    fun restart() {
        placed = false
    }

    /** [at]: posição do primeiro dos [frames] quadros de [data] (canais intercalados). */
    @Synchronized
    fun push(at: Long, data: ShortArray, frames: Int) {
        require(frames <= capacity / 2)
        if (frames == 0) return
        val off = at - end
        if (!placed || (abs(off) > JUMP && end <= readTo)) {
            place(at, data, frames)
            return
        }
        if (abs(off) <= JUMP) {
            suspects = 0
            error += (off - error) * min(1.0, frames / FILTER)
            val fix = when {
                frames < MIN_FIX || abs(error) <= TOLERANCE -> 0
                error > 0 -> max(1, frames / 1000)
                else -> -max(1, frames / 1000)
            }
            error -= fix
            append(data, frames, fix)
            return
        }
        // Um carimbo isolado não basta para abrir ou fechar um buraco no meio do som. Enquanto se
        // confirma, o bloco entra em seguida; o mixador anda atrás e o conserto ainda chega a tempo.
        if (suspects == 0 || (off > 0) != (suspectBy > 0)) {
            suspects = 0
            suspectAt = end
            suspectBy = off
        } else if (abs(off) < abs(suspectBy)) {
            suspectBy = off
        }
        suspects++
        append(data, frames, 0)
        if (suspects >= CONFIRM) {
            suspects = 0
            jumps++
            error = 0.0
            if (suspectBy > 0) open(suspectBy) else close(-suspectBy)
        }
    }

    /**
     * Soma os [frames] quadros a partir de [at] em [into] (estéreo intercalado) com [gain] e devolve o
     * maior valor absoluto da fonte, sem o ganho. O que for anterior ao fim desta leitura não volta mais.
     */
    @Synchronized
    fun mixInto(into: FloatArray, at: Long, frames: Int, gain: Float): Int {
        readTo = max(readTo, at + frames)
        val from = max(at, valid)
        val to = min(at + frames, end)
        var peak = 0
        var out = ((from - at) * 2).toInt()
        var p = from
        while (p < to) {
            val i = index(p)
            val left = ring[i].toInt()
            val right = if (channels == 2) ring[i + 1].toInt() else left
            into[out] += left * gain
            into[out + 1] += right * gain
            peak = max(peak, max(abs(left), abs(right)))
            out += 2
            p++
        }
        return peak
    }

    private fun index(position: Long) = (position and mask).toInt() * channels

    private fun place(at: Long, data: ShortArray, frames: Int) {
        val old = end
        val unread = end > readTo && end > valid
        if (placed) jumps++
        when {
            // Reaberta antes de o mixador consumir o que havia: guarda o resto e põe silêncio no meio.
            unread && at > end -> silence(end, min(at, end + capacity))
            // O relógio novo diz que o começo já foi coberto: a sobra antiga dali em diante cai.
            unread -> valid = min(valid, at)
            else -> valid = at
        }
        placed = true
        error = 0.0
        suspects = 0
        before.fill(0)
        end = at
        append(data, frames, 0)
        if (at != old) fade(at, min(FADE.toLong(), frames.toLong()).toInt(), rising = true)
    }

    private fun append(data: ShortArray, frames: Int, fix: Int) {
        if (fix == 0) {
            val head = min(frames, capacity - (end and mask).toInt())
            data.copyInto(ring, index(end), 0, head * channels)
            data.copyInto(ring, 0, head * channels, frames * channels)
        } else {
            stretch(data, frames, frames + fix)
        }
        for (c in 0 until channels) {
            before[c] = if (frames > 1) data[(frames - 2) * channels + c] else before[channels + c]
            before[channels + c] = data[(frames - 1) * channels + c]
        }
        end += frames + fix
        valid = max(valid, end - capacity)
    }

    /** Escreve [frames] quadros em [target] posições. O último cai exato, então o bloco seguinte continua dele. */
    private fun stretch(data: ShortArray, frames: Int, target: Int) {
        for (k in 0 until target) {
            val x = (k + 1L) * frames
            val i = (x / target).toInt() - 1
            val t = (x % target).toFloat() / target
            val o = index(end + k)
            for (c in 0 until channels) {
                val a = sample(data, frames, i - 1, c)
                val b = sample(data, frames, i, c)
                val d = sample(data, frames, i + 1, c)
                val e = sample(data, frames, i + 2, c)
                // Catmull-Rom: preserva os agudos bem melhor que a interpolação linear.
                val v = b + 0.5f * t * (d - a + t * (2 * a - 5 * b + 4 * d - e + t * (3 * (b - d) + e - a)))
                ring[o + c] = toPcm(v)
            }
        }
    }

    private fun sample(data: ShortArray, frames: Int, i: Int, c: Int): Float =
        if (i < 0) before[max(i + 2, 0) * channels + c].toFloat() else data[min(i, frames - 1) * channels + c].toFloat()

    /** Abre [gap] quadros de silêncio em suspectAt, empurrando para a frente o que já entrou depois. */
    private fun open(gap: Long) {
        val by = min(gap, capacity / 2L)
        val from = max(max(suspectAt, readTo), valid)
        var p = end - 1
        while (p >= from) {
            copy(p, p + by)
            p--
        }
        silence(from, from + by)
        end += by
        valid = max(valid, end - capacity)
        fade(from - FADE, FADE, rising = false)
        fade(from + by, FADE, rising = true)
    }

    /** Tira [by] quadros repetidos a partir de suspectAt, cruzando as duas pontas. */
    private fun close(by: Long) {
        val from = max(max(suspectAt, readTo), valid)
        val left = max(0L, end - from - by)
        for (k in 0 until left) {
            if (k < FADE) {
                val mix = (k + 1f) / (FADE + 1)
                val a = index(from + k)
                val b = index(from + by + k)
                for (c in 0 until channels) ring[a + c] = toPcm(ring[a + c] * (1 - mix) + ring[b + c] * mix)
            } else {
                copy(from + by + k, from + k)
            }
        }
        end = min(end, from + left)
    }

    private fun copy(from: Long, to: Long) {
        val a = index(from)
        val b = index(to)
        for (c in 0 until channels) ring[b + c] = ring[a + c]
    }

    private fun silence(from: Long, to: Long) {
        var p = from
        while (p < to) {
            val i = index(p)
            for (c in 0 until channels) ring[i + c] = 0
            p++
        }
    }

    private fun fade(from: Long, frames: Int, rising: Boolean) {
        for (k in 0 until frames) {
            val p = from + k
            if (p < valid || p >= end) continue
            val gain = (if (rising) k + 1f else (frames - k).toFloat()) / (frames + 1)
            val i = index(p)
            for (c in 0 until channels) ring[i + c] = toPcm(ring[i + c] * gain)
        }
    }

    companion object {
        /** Acima disto é buraco ou sobreposição, não deriva: 40 ms. */
        const val JUMP = AUDIO_RATE / 25

        /** Erro médio aceito antes de corrigir: 2 ms. Som e imagem só se percebem fora perto de 40 ms. */
        const val TOLERANCE = AUDIO_RATE / 500

        /** Constante do filtro do erro: 2 s. O carimbo oscila um período do hardware a cada leitura. */
        private const val FILTER = AUDIO_RATE * 2.0

        /** Em bloco menor que 2 ms, um quadro a mais já mudaria o tom. */
        private const val MIN_FIX = AUDIO_RATE / 500

        /** Blocos seguidos fora do lugar para acreditar em um salto. */
        private const val CONFIRM = 3

        private const val FADE = AUDIO_RATE / 500
    }
}

internal fun toPcm(v: Float): Short =
    (if (v >= 0) v + 0.5f else v - 0.5f).toInt().coerceIn(-32768, 32767).toShort()
