package lume.core

import java.nio.ByteBuffer

/**
 * Escreve caixas de MP4 em duas passadas pelo mesmo código: a primeira só mede, a segunda já sabe todos
 * os tamanhos. Assim o índice de uma gravação de horas sai em pedaços de 64 KB, sem ser montado na RAM.
 */
internal class Mp4Boxes private constructor(private val file: MediaFile?) {
    private var sizes = IntArray(64)
    private var boxes = 0
    private val open = IntArray(16)
    private val openAt = LongArray(16)
    private var depth = 0
    private var position = 0L
    private var out: ByteBuffer? = null
    private var fileAt = 0L

    /** Tamanho total. Só vale na segunda passada. */
    var total = 0L
        private set

    inline fun box(kind: String, body: Mp4Boxes.() -> Unit) {
        begin(kind)
        body()
        end()
    }

    inline fun full(kind: String, version: Int, flags: Int, body: Mp4Boxes.() -> Unit) = box(kind) {
        u32((version shl 24 or flags).toLong())
        body()
    }

    fun begin(kind: String) {
        if (boxes == sizes.size) sizes = sizes.copyOf(boxes * 2)
        open[depth] = boxes
        openAt[depth++] = position
        u32(sizes[boxes++].toLong())
        text(kind)
    }

    fun end() {
        depth--
        sizes[open[depth]] = Math.toIntExact(position - openAt[depth])
    }

    fun u8(v: Int) {
        room(1)?.put(v.toByte())
    }

    fun u16(v: Int) {
        room(2)?.putShort(v.toShort())
    }

    fun u32(v: Long) {
        room(4)?.putInt(v.toInt())
    }

    fun u32(v: Int) = u32(v.toLong())

    fun u64(v: Long) {
        room(8)?.putLong(v)
    }

    fun zeros(n: Int) = repeat(n) { u8(0) }

    fun text(s: String) = s.forEach { u8(it.code) }

    fun bytes(v: ByteArray, from: Int = 0, count: Int = v.size) {
        for (i in from until from + count) u8(v[i].toInt())
    }

    private fun room(n: Int): ByteBuffer? {
        position += n
        val b = out ?: return null
        if (b.remaining() < n) flush(b)
        return b
    }

    private fun flush(b: ByteBuffer) {
        val target = checkNotNull(file)
        b.flip()
        val n = b.remaining()
        target.write(fileAt, b)
        fileAt += n
        b.clear()
    }

    private inline fun passes(buffer: (Long) -> ByteBuffer, body: Mp4Boxes.() -> Unit): ByteBuffer {
        body()
        total = position
        position = 0
        boxes = 0
        val b = buffer(total)
        out = b
        body()
        return b
    }

    companion object {
        fun bytes(body: Mp4Boxes.() -> Unit): ByteArray =
            Mp4Boxes(null).passes({ ByteBuffer.allocate(it.toInt()) }, body).array()

        /** Escreve em [file] a partir de [at], passando por [scratch]. Devolve quantos bytes foram. */
        fun write(file: MediaFile, at: Long, scratch: ByteBuffer, body: Mp4Boxes.() -> Unit): Long {
            val boxes = Mp4Boxes(file)
            boxes.fileAt = at
            val b = boxes.passes({ scratch.clear(); scratch }, body)
            boxes.flush(b)
            return boxes.total
        }
    }
}
