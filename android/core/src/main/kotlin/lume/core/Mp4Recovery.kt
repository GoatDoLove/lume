package lume.core

import java.io.IOException
import java.nio.ByteBuffer

class Mp4Recovered(val durationUs: Long, val width: Int, val height: Int)

/**
 * Transforma um arquivo interrompido em qualquer ponto (gravando, fechando ou no meio deste conserto) em
 * MP4 comum, com tudo até o último fragmento inteiro. Não lê a mídia, só os índices. Pode ser repetido.
 */
class Mp4Recovery(private val file: MediaFile) {
    private var buffer = ByteBuffer.allocate(64 * 1024)
    private val size = file.size
    private val tracks = ArrayList<Mp4Track>()
    private var createdAtMs = 0L

    /**
     * `null`: não há nenhum quadro no arquivo.
     * @throws IOException se ele não pôde ser lido, escrito ou não é nosso; nesse caso não foi destruído.
     */
    fun run(): Mp4Recovered? {
        val start = Mp4Writer.HEAD.size + Mp4Writer.RESERVED
        val head = load(0, minOf(size, Mp4Writer.HEAD.size.toLong()).toInt())
        for (i in 0 until head.limit()) {
            if (head.get(i) != Mp4Writer.HEAD[i]) throw IOException("cabeçalho desconhecido")
        }
        // O que há nos 16 bytes reservados não importa: a troca deles pode ter parado no meio.
        var at = start.toLong()
        var end = at
        while (true) {
            val box = boxAt(at) ?: break
            val next = when (box.kind) {
                MOOV -> if (readInit(box)) box.end else break
                MOOF -> readFragment(box) ?: break
                else -> break
            }
            end = next
            at = next
        }
        val video = tracks.find { it.video && it.count > 0 }
        if (video == null) {
            if (!tornAt(end)) throw IOException("conteúdo ilegível em $end")
            return null
        }
        // O último quadro cobre o som que veio depois dele.
        val audioEnd = tracks.filter { !it.video && it.count > 0 }.maxOfOrNull { it.end * video.scale / it.scale } ?: 0
        if (audioEnd > video.end) video.endAt(audioEnd)
        file.truncate(end)
        Mp4Writer(file, ByteBuffer.allocate(64 * 1024), tracks, createdAtMs, end).finish()
        return Mp4Recovered(video.end * 1_000_000 / video.scale, video.width, video.height)
    }

    /** O que há em [at] é só uma caixa nossa que não acabou de ser escrita. */
    private fun tornAt(at: Long): Boolean {
        if (at + 8 > size) return true
        val b = load(at, 8)
        val kind = b.getInt(4)
        val next = at + (b.getInt(0).toLong() and 0xffffffffL)
        if (kind != MOOV && kind != MOOF && kind != MDAT) return false
        return next > size || kind == MOOF && tornAt(next)
    }

    private class Box(val kind: Int, val start: Long, val end: Long)

    private fun boxAt(at: Long): Box? {
        if (at + 8 > size) return null
        val b = load(at, 8)
        val end = at + (b.getInt(0).toLong() and 0xffffffffL)
        return if (end < at + 8 || end > size) null else Box(b.getInt(4), at, end)
    }

    /** O buffer com [count] bytes a partir de [at]; índices começam em 0. */
    private fun load(at: Long, count: Int): ByteBuffer {
        if (buffer.capacity() < count) buffer = ByteBuffer.allocate(count)
        buffer.clear().limit(count)
        while (buffer.hasRemaining()) {
            if (file.read(at + buffer.position(), buffer) < 0) throw IOException("fim inesperado em $at")
        }
        buffer.flip()
        return buffer
    }

    /** Chama [each] para cada caixa filha, já sem o cabeçalho dela. `false` se alguma não cabe. */
    private inline fun children(b: ByteBuffer, from: Int, to: Int, each: (kind: Int, from: Int, to: Int) -> Unit): Boolean {
        var at = from
        while (at < to) {
            if (at + 8 > to) return false
            val n = b.getInt(at)
            if (n < 8 || n > to - at) return false
            each(b.getInt(at + 4), at + 8, at + n)
            at += n
        }
        return true
    }

    /** Lê as faixas de um índice vazio. `false` se é o índice completo do fim, ou está estragado. */
    private fun readInit(box: Box): Boolean {
        if (box.end - box.start > MAX_INIT) return false
        val b = load(box.start, (box.end - box.start).toInt())
        val found = ArrayList<Mp4Track>()
        var fragmented = false
        var created = 0L
        try {
            children(b, 8, b.limit()) { kind, from, to ->
                when (kind) {
                    MVEX -> fragmented = true
                    MVHD -> created = (b.getLong(from + 4) - MP4_EPOCH) * 1000
                    TRAK -> found += readTrack(b, from, to) ?: return false
                }
            }
        } catch (_: IndexOutOfBoundsException) {
            return false // índice estragado: o chamador para aqui
        }
        if (!fragmented || found.isEmpty()) return false
        createdAtMs = created
        for (t in found) if (tracks.none { it.id == t.id }) tracks += t
        return true
    }

    private fun readTrack(b: ByteBuffer, from: Int, to: Int): Mp4Track? {
        var id = 0
        var width = 0
        var height = 0
        var scale = 0
        var entry: ByteArray? = null
        fun walk(from: Int, to: Int): Boolean = children(b, from, to) { kind, start, end ->
            when (kind) {
                TKHD -> {
                    id = b.getInt(start + 20)
                    width = b.getInt(start + 88) ushr 16
                    height = b.getInt(start + 92) ushr 16
                }
                MDHD -> scale = b.getInt(start + 20)
                STSD -> entry = ByteArray(end - start - 8) { b.get(start + 8 + it) }
                MDIA, MINF, STBL -> if (!walk(start, end)) return false
            }
        }
        if (!walk(from, to) || scale <= 0 || (id != Mp4Track.VIDEO_ID && id != Mp4Track.AUDIO_ID)) return null
        return Mp4Track(id == Mp4Track.VIDEO_ID, width, height, scale, 1, entry ?: return null)
    }

    private class Run(val track: Mp4Track, val time: Long, val count: Int, val entries: Int, val bytes: Long)

    /** Acrescenta às faixas um fragmento e devolve onde ele acaba; `null` se não está inteiro. */
    private fun readFragment(moof: Box): Long? {
        val mdat = boxAt(moof.end) ?: return null
        val length = moof.end - moof.start
        if (mdat.kind != MDAT || length > MAX_MOOF) return null
        val b = load(moof.start, length.toInt())
        val runs = ArrayList<Run>()
        var data = length + 8
        try {
            val whole = children(b, 8, b.limit()) { kind, from, to ->
                if (kind == TRAF) {
                    val run = readRun(b, from, to, data) ?: return null
                    data += run.bytes
                    runs += run
                }
            }
            if (!whole) return null
        } catch (_: IndexOutOfBoundsException) {
            return null // índice estragado: este fragmento não conta
        }
        if (moof.start + data != mdat.end) return null
        var chunk = moof.end + 8
        for (run in runs) {
            var time = run.time
            for (i in 0 until run.count) {
                val at = run.entries + i * 12
                val duration = b.getInt(at)
                run.track.add(time, b.getInt(at + 4), b.getInt(at + 8) == Mp4Writer.SYNC_FLAGS, duration)
                time += duration
            }
            run.track.commit(chunk)
            chunk += run.bytes
        }
        return mdat.end
    }

    private fun readRun(b: ByteBuffer, from: Int, to: Int, dataAt: Long): Run? {
        var track: Mp4Track? = null
        var time = -1L
        var count = 0
        var entries = 0
        var bytes = 0L
        val whole = children(b, from, to) { kind, start, end ->
            when (kind) {
                TFHD -> track = tracks.find { it.id == b.getInt(start + 4) }
                TFDT -> time = b.getLong(start + 4)
                TRUN -> {
                    count = b.getInt(start + 4)
                    entries = start + 12
                    if (count <= 0 || (end - entries).toLong() != count * 12L) return null
                    if (b.getInt(start + 8).toLong() != dataAt) return null
                    for (i in 0 until count) {
                        val size = b.getInt(entries + i * 12 + 4)
                        if (b.getInt(entries + i * 12) <= 0 || size <= 0) return null
                        bytes += size
                    }
                }
            }
        }
        val t = track
        if (!whole || t == null || count == 0 || time < 0 || t.count > 0 && time <= t.last) return null
        return Run(t, time, count, entries, bytes)
    }

    private companion object {
        const val MAX_INIT = 1L shl 20
        const val MAX_MOOF = 64L shl 20
        const val MOOV = 0x6d6f6f76
        const val MOOF = 0x6d6f6f66
        const val MDAT = 0x6d646174
        const val MVEX = 0x6d766578
        const val MVHD = 0x6d766864
        const val TRAK = 0x7472616b
        const val TKHD = 0x746b6864
        const val MDHD = 0x6d646864
        const val MDIA = 0x6d646961
        const val MINF = 0x6d696e66
        const val STBL = 0x7374626c
        const val STSD = 0x73747364
        const val TRAF = 0x74726166
        const val TFHD = 0x74666864
        const val TFDT = 0x74666474
        const val TRUN = 0x7472756e
    }
}
