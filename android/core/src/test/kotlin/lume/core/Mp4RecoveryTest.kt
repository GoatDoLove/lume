package lume.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.TreeMap
import kotlin.random.Random

class Mp4RecoveryTest {
    private val clip = Media.clip(Codec.H264)
    private val pieces = BitstreamPieces()

    private fun mp4(s: Sample): ByteBuffer {
        val data = ByteBuffer.wrap(s.data)
        pieces.scan(if (s.kind == TrackKind.VIDEO) Codec.H264 else null, data)
        return ByteBuffer.allocate(pieces.size).also { pieces.copy(data, it, 0); it.clear() }
    }

    /** Grava 8 s em fragmentos de 1 s; o som só ganha faixa no terceiro. Anota (bytes, quadros) a cada um. */
    private fun recording(): Pair<LoggedFile, List<Pair<Long, Int>>> {
        val file = LoggedFile()
        val video = Mp4Track.of(clip.format)!!
        val sound = Mp4Track.of(Media.audioFormat)
        val w = Mp4Writer(file, ByteBuffer.allocate(4096), mutableListOf(video), 1_700_000_000_000, 0)
        val marks = ArrayList<Pair<Long, Int>>()
        w.writeInit()
        for (second in 0 until Media.SECONDS) {
            val range = second * 1_000_000L until (second + 1) * 1_000_000L
            if (second == 2) {
                w.tracks += sound
                w.writeInit()
            }
            val data = ArrayList<ByteBuffer>()
            for (s in clip.samples.filter { it.timeUs in range }) {
                data += mp4(s).also { video.add(s.timeUs * 9 / 100, it.remaining(), s.key) }
            }
            if (second >= 2) {
                for (s in Media.audio.filter { it.timeUs in range }) {
                    data += mp4(s).also { sound.add(Math.round(s.timeUs * 0.048), it.remaining(), true) }
                }
            }
            w.flush(data)
            marks += file.written to video.count
        }
        w.finish()
        return file to marks
    }

    @Test fun `interrompido em qualquer byte guarda tudo ate o ultimo fragmento bom`() {
        val (file, marks) = recording()
        val random = Random(7)
        val total = file.written
        // Todos os bytes perto de cada fronteira (começo, fragmentos, índice, troca do cabeçalho) e muitos outros.
        val stops = sortedSetOf<Long>()
        for (at in listOf(0L, total) + marks.map { it.first }) for (d in -24..24) stops += (at + d).coerceIn(0, total)
        repeat(700) { stops += random.nextLong(total) }
        repeat(100) { stops += random.nextLong(3000) }
        repeat(100) { stops += random.nextLong(marks.last().first, total) }
        for ((n, stop) in stops.withIndex()) {
            val cut = file.stoppedAt(stop)
            val expected = marks.lastOrNull { it.first <= stop }?.second ?: 0
            val r = Mp4Recovery(cut).run()
            if (expected == 0) {
                assertNull("em $stop", r)
                continue
            }
            assertNotNull("em $stop", r)
            assertEquals("em $stop", expected / 60.0, r!!.durationUs / 1e6, 0.03)
            assertEquals("em $stop", expected, countFrames(cut))
            if (n % 10 != 0) continue
            // Repetir o conserto, ou interrompê-lo e repetir, dá no mesmo arquivo.
            val again = cut.stoppedAgain(random)
            assertNotNull(Mp4Recovery(again).run())
            assertArrayEquals("em $stop", cut.bytes(), again.bytes())
        }
    }

    /** O arquivo já consertado, com o começo do segundo conserto escrito por cima até um ponto qualquer. */
    private fun LoggedFile.stoppedAgain(random: Random): LoggedFile {
        val fixed = bytes()
        val second = LoggedFile(fixed.copyOf())
        Mp4Recovery(second).run()
        val moov = String(fixed, Charsets.ISO_8859_1).lastIndexOf("moov") - 4
        return LoggedFile(fixed.copyOf(moov + random.nextInt(fixed.size - moov)))
    }

    /** O número de amostras de vídeo no índice final. */
    private fun countFrames(f: LoggedFile): Int {
        val tail = f.bytes().let { it.copyOfRange(maxOf(0, it.size - 40_000), it.size) }
        val text = String(tail, Charsets.ISO_8859_1)
        return ByteBuffer.wrap(tail).getInt(text.indexOf("stsz", text.lastIndexOf("moov")) + 12)
    }

    @Test fun `o arquivo consertado abre em um leitor independente`() {
        val (file, marks) = recording()
        for (stop in listOf(marks[0].first, marks[1].first + 5000, marks[4].first - 1, marks[6].first + 30, marks[7].first + 100, file.written - 9, file.written)) {
            val cut = file.stoppedAt(stop)
            Mp4Recovery(cut).run()
            val path = File(workDir, "corte-$stop.mp4").apply { writeBytes(cut.bytes()) }
            val p = Probe(path.path).decode()
            assertEquals(marks.last { it.first <= stop }.second, p.frames)
            if (stop > marks[2].first) assertEquals(3.0, p.beeps().getOrElse(1) { 3.0 }, 0.03)
        }
        // O que está só fragmentado também abre, sem conserto.
        val raw = File(workDir, "cru.mp4").apply { writeBytes(file.stoppedAt(marks[1].first).bytes()) }
        assertEquals(120, sh("ffprobe", "-v", "error", "-count_packets", "-show_entries", "stream=nb_read_packets", "-of", "csv=p=0", raw.path).trim().trim(',').toInt())
    }

    @Test fun `nao destroi o que nao entende`() {
        val (file, marks) = recording()
        val foreign = LoggedFile(ByteArray(9000) { it.toByte() })
        assertThrows(IOException::class.java) { Mp4Recovery(foreign).run() }
        assertEquals(9000, foreign.size)
        // Queda de energia: o tamanho chegou ao disco, o conteúdo não.
        val zeros = LoggedFile(file.stoppedAt(marks[0].first).bytes().also { it.fill(0, 1000) })
        assertThrows(IOException::class.java) { Mp4Recovery(zeros).run() }
        val hole = LoggedFile(file.stoppedAt(marks[5].first).bytes().also { it.fill(0, marks[2].first.toInt()) })
        assertEquals(3.0, Mp4Recovery(hole).run()!!.durationUs / 1e6, 0.03)
        // Lixo no meio dos índices nunca derruba o conserto.
        val random = Random(3)
        repeat(300) {
            val b = file.stoppedAt(marks[3].first).bytes()
            repeat(4) { b[random.nextInt(if (random.nextBoolean()) 1500 else b.size)] = random.nextInt().toByte() }
            try {
                Mp4Recovery(LoggedFile(b)).run()
            } catch (_: IOException) {
                // recusar é aceitável
            }
        }
    }

    /** Guarda só escritas pequenas (índices); a mídia vira buraco. */
    private class HollowFile : MediaFile {
        val kept = TreeMap<Long, ByteArray>()
        override var size = 0L
        override fun write(position: Long, data: ByteBuffer) {
            size = maxOf(size, position + data.remaining())
            if (data.remaining() < 1 shl 20) kept[position] = ByteArray(data.remaining()).also { data.get(it) }
        }
        override fun read(position: Long, into: ByteBuffer): Int {
            if (position >= size) return -1
            val e = kept.floorEntry(position)
            val skip = if (e == null) 0 else (position - e.key).toInt()
            if (e == null || skip >= e.value.size) {
                into.put(0)
                return 1
            }
            val n = minOf(into.remaining(), e.value.size - skip)
            into.put(e.value, skip, n)
            return n
        }
        override fun truncate(size: Long) {
            this.size = minOf(size, this.size)
            kept.tailMap(size).clear()
        }
        override fun sync() {}
        override fun close() {}
    }

    @Test fun `gravacao de mais de 4 GB`() {
        val file = HollowFile()
        val video = Mp4Track.of(clip.format)!!
        val w = Mp4Writer(file, ByteBuffer.allocate(65536), mutableListOf(video), 0, 0)
        w.writeInit()
        val media = ByteBuffer.allocate(8 shl 20)
        val fragments = 640
        repeat(fragments) { f ->
            repeat(8) { video.add((f * 8L + it) * 1500, 1 shl 20, it == 0) }
            media.clear()
            w.flush(listOf(media))
        }
        val interrupted = HollowFile().also { it.kept.putAll(file.kept); it.size = file.size + 3 }
        w.finish()
        val r = Mp4Recovery(interrupted).run()!!
        assertEquals(fragments * 8 / 60.0, r.durationUs / 1e6, 0.001)
        assertEquals(file.size, interrupted.size)
        for ((at, b) in file.kept) assertArrayEquals("em $at", b, interrupted.kept[at])

        val path = File(workDir, "grande.mp4")
        RandomAccessFile(path, "rw").use { f ->
            f.setLength(file.size)
            for ((at, b) in file.kept) {
                f.seek(at)
                f.write(b)
            }
        }
        val packets = sh("ffprobe", "-v", "quiet", "-show_entries", "packet=pos,size", "-of", "csv=p=0", path.path).trim().lines()
        assertEquals(fragments * 8, packets.size)
        val (size, pos) = packets.last().split(",").map { it.toLong() }
        assertEquals(1L shl 20, size)
        assertTrue("$pos", pos > 1L shl 32)
        path.delete()
    }
}
