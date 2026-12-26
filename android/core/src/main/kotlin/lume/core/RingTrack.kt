package lume.core

import java.nio.ByteBuffer

/**
 * Anel de uma faixa: os bytes em [memory] e o índice em arrays fixos. Nada aloca por amostra.
 *
 * Cada amostra tem um número que só cresce; valem as de [tail] até [head], exclusive. Só se chama com a
 * trava de [RingOutput]. A exceção é ler amostras que alguém segurou (`pin`): elas não mudam de lugar,
 * então a thread de escrita as lê sem travar os encoders.
 */
internal class RingTrack(val memory: ByteBuffer, entries: Int) {
    private val mask = entries - 1
    private val offsets = IntArray(entries)
    private val sizes = IntArray(entries)
    private val times = LongArray(entries)
    private val tags = IntArray(entries)

    /** Total de bytes recebidos antes de cada amostra. */
    private val before = LongArray(entries)
    private var received = 0L
    private var write = 0

    var tail = 0L
        private set
    var head = 0L
        private set

    /** O último quadro-chave recebido, e o primeiro depois de [tail]: o próximo ponto de corte. -1 se não há. */
    var lastKey = -1L
        private set
    private var nextKey = -1L

    /** Tempo da amostra mais nova. */
    var newest = Long.MIN_VALUE
        private set

    init {
        require(entries and mask == 0)
    }

    val capacity get() = memory.capacity()
    fun offset(i: Long) = offsets[(i and mask.toLong()).toInt()]
    fun size(i: Long) = sizes[(i and mask.toLong()).toInt()]
    fun time(i: Long) = times[(i and mask.toLong()).toInt()]
    fun key(i: Long) = tags[(i and mask.toLong()).toInt()] and 1 != 0
    fun format(i: Long) = tags[(i and mask.toLong()).toInt()] ushr 1
    fun bytesSince(i: Long) = if (i >= head) 0 else received - before[(i and mask.toLong()).toInt()]

    private val used: Int
        get() {
            if (tail == head) return 0
            val first = offset(tail)
            return if (write > first) write - first else capacity - first + write
        }

    /**
     * Lugar para [bytes] seguidos, descartando as amostras mais antigas que forem preciso, menos as de
     * [pin] em diante. -1 se não coube.
     */
    fun reserve(bytes: Int, pin: Long): Int {
        if (bytes > capacity) return -1
        while (true) {
            if (head - tail <= mask) {
                val at = place(bytes)
                if (at >= 0) return at
            }
            if (tail == head || tail >= pin) return -1
            drop(tail + 1)
        }
    }

    private fun place(bytes: Int): Int {
        if (tail == head) write = 0
        val first = if (tail == head) capacity else offset(tail)
        return when {
            write <= first -> if (first - write >= bytes) write else -1
            capacity - write >= bytes -> write
            first >= bytes -> 0
            else -> -1
        }
    }

    fun commit(at: Int, bytes: Int, timeUs: Long, key: Boolean, format: Int) {
        val i = (head and mask.toLong()).toInt()
        offsets[i] = at
        sizes[i] = bytes
        times[i] = timeUs
        tags[i] = format shl 1 or if (key) 1 else 0
        before[i] = received
        received += bytes
        write = at + bytes
        newest = maxOf(newest, timeUs)
        if (key) {
            lastKey = head
            if (nextKey < 0 && head > tail) nextKey = head
        }
        head++
    }

    /**
     * Descarta grupos de quadros antigos enquanto o que sobra cobre [keepUs], ou enquanto o anel passa de
     * [softBytes]. Não toca nas amostras de [pin] em diante.
     */
    fun trim(pin: Long, keepUs: Long, softBytes: Int) {
        while (nextKey in 0..pin && (newest - time(nextKey) >= keepUs || used > softBytes)) drop(nextKey)
    }

    private fun drop(until: Long) {
        tail = until
        if (nextKey < 0 || nextKey > tail) return
        nextKey = -1
        for (i in tail + 1 until head) {
            if (key(i)) {
                nextKey = i
                break
            }
        }
    }

    /** O primeiro quadro-chave guardado, ou -1. */
    fun firstKey(): Long = if (tail < head && key(tail)) tail else nextKey

    /** O último quadro-chave até [timeUs]; se não há, o primeiro de todos. */
    fun keyAt(timeUs: Long): Long {
        for (i in head - 1 downTo tail) if (key(i) && time(i) <= timeUs) return i
        return firstKey()
    }

    /** A primeira das amostras mais novas que [timeUs]. */
    fun since(timeUs: Long): Long {
        var i = head
        while (i > tail && time(i - 1) >= timeUs) i--
        return i
    }
}
