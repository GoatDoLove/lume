package lume.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import kotlin.math.abs
import kotlin.random.Random

/** A saída inteira, das amostras ao arquivo, conferida por um leitor independente (ffmpeg). */
class RingOutputTest {
    private fun assertSync(p: Probe, expected: Int, tolerance: Double = 0.016) {
        val flashes = p.flashes()
        val beeps = p.beeps()
        assertEquals("clarões $flashes", expected, flashes.size)
        assertEquals("bipes $beeps", expected, beeps.size)
        for ((f, b) in flashes.zip(beeps)) assertTrue("clarão $f, bipe $b", abs(f - b) < tolerance)
    }

    private fun near(expected: Double, actual: Double, tolerance: Double = 0.03) =
        assertTrue("esperava $expected, veio $actual", abs(expected - actual) <= tolerance)

    @Test fun `cada codec vira um MP4 comum e sincronizado`() {
        for ((codec, tag) in listOf(Codec.H264 to "avc1", Codec.HEVC to "hvc1", Codec.AV1 to "av01")) {
            Session("codec-$codec").use { s ->
                s.at(0.0) { beginRecording() }.video(Media.clip(codec)).audio().run().end(8.0)
                assertNull(s.awaitEnd())
                val p = Probe(s.saved.single().uri).decode()
                assertEquals(tag, p.video["codec_tag_string"])
                assertEquals(480, p.frames)
                near(8.0, p.seconds, 0.001)
                near(8.0, p.audioSeconds)
                assertEquals(8000, s.saved.single().durationMs)
                assertSync(p, 8)
                assertTrue("${s.files.all[0].writes} escritas", s.files.all[0].writes < 30)
                val bytes = String(java.io.File(s.saved[0].uri).readBytes(), Charsets.ISO_8859_1)
                assertEquals("mdat", bytes.substring(32, 36))
                assertTrue("BT.709", "colrnclx\u0000\u0001\u0000\u0001\u0000\u0001\u0000" in bytes)
            }
        }
    }

    @Test fun `pausas somem do video e do som juntos`() {
        Session("pausas").use { s ->
            s.at(0.0) { beginRecording() }
                .at(1.55) { pauseRecording() }.at(2.9) { resumeRecording() } // volta no quadro-chave de 3.0
                .at(4.313) { pauseRecording() }.at(5.77) { resumeRecording() } // 6.0
                .at(6.5) { pauseRecording() }.at(6.81) { resumeRecording() } // 7.0
                .video(Media.clip(Codec.H264)).audio().run().end(8.0)
            assertNull(s.awaitEnd())
            val p = Probe(s.saved.single().uri).decode()
            near(1.55 + 1.313 + 0.5 + 1.0, p.seconds, 0.002)
            near(p.seconds, p.audioSeconds)
            // Um bipe bem no corte perde o começo: some a isso até meia amostra de AAC de ajuste.
            assertSync(p, 6, 0.024)
            near(p.seconds, s.output.stats.recordedUs / 1e6, 0.01)
            assertTrue("${s.keyframesAsked}", s.keyframesAsked in 1..4) // pedidos juntos viram um só
        }
    }

    @Test fun `comeca no quadro-chave e aceita som antes depois ausente ou interrompido`() {
        val clip = Media.clip(Codec.H264)
        Session("no-meio").use { s ->
            s.at(2.7) { beginRecording() }.video(clip).audio().run().end(8.0)
            assertNull(s.awaitEnd())
            val p = Probe(s.saved.single().uri).decode()
            assertEquals(300, p.frames)
            assertSync(p, 5)
        }
        Session("som-depois").use { s ->
            s.at(0.0) { beginRecording() }.video(clip).audio(from = 4.4).run().end(8.0)
            assertNull(s.awaitEnd())
            val p = Probe(s.saved.single().uri).decode()
            assertEquals(480, p.frames)
            near(4.0, p.flashes()[4], 0.001)
            assertEquals(3, p.beeps().size)
            for (i in 0..2) near(5.0 + i, p.beeps()[i], 0.016)
        }
        Session("sem-som").use { s ->
            s.at(0.0) { beginRecording() }.video(clip).run().end(8.0)
            assertNull(s.awaitEnd())
            assertNull(Probe(s.saved.single().uri).decode().audio)
        }
        Session("som-para").use { s ->
            s.at(0.0) { beginRecording() }.video(clip).audio(until = 3.5).run().end(8.0)
            assertNull(s.awaitEnd())
            val p = Probe(s.saved.single().uri).decode()
            assertEquals(480, p.frames)
            near(3.5, p.audioSeconds)
        }
    }

    @Test fun `som falha e volta sem perder o sincronismo`() {
        Session("som-volta").use { s ->
            s.at(0.0) { beginRecording() }.video(Media.clip(Codec.H264)).audio(until = 2.5).audio(from = 4.5).run().end(8.0)
            assertNull(s.awaitEnd())
            val p = Probe(s.saved.single().uri).decode()
            assertEquals(3 + 3, p.beeps().size)
            near(5.0, p.beeps()[3], 0.016)
        }
    }

    @Test fun `tela parada conta no tempo`() {
        val still = Media.Clip(Media.clip(Codec.H264).format, Media.clip(Codec.H264).samples.take(5))
        Session("parada").use { s ->
            // Nenhum quadro depois do comando: começa pelo último quadro-chave do anel.
            s.video(still).at(1.0) { beginRecording() }.run().end(9.0)
            assertNull(s.awaitEnd())
            near(8.0, Probe(s.saved.single().uri).decode().seconds, 0.001)
        }
        Session("parada-close").use { s ->
            s.video(still).at(1.0) { beginRecording() }.audio(until = 5.0).run()
            s.now = Session.START + 5_300_000
            s.close()
            near(4.0, Probe(s.saved.single().uri).decode().seconds)
        }
    }

    @Test fun `replay sai do quadro-chave certo sem parar a gravacao`() {
        Session("replay", replaySeconds = 3).use { s ->
            // O disco lento deixa o replay e a gravação disputarem a mesma thread.
            s.files.beforeWrite = { _, _, _ -> Thread.sleep(5) }
            s.at(0.0) { beginRecording() }.at(6.5) { saveReplay() }.video(Media.clip(Codec.H264)).audio().run().end(8.0)
            assertNull(s.awaitEnd(VideoKind.REPLAY))
            assertNull(s.awaitEnd())
            val replay = Probe(s.saved.first { it.kind == VideoKind.REPLAY }.uri).decode()
            near(3.5, replay.seconds, 0.001) // o quadro-chave de 3.0
            near(3.5, replay.audioSeconds)
            assertSync(replay, 4)
            val recording = Probe(s.saved.first { it.kind == VideoKind.RECORDING }.uri).decode()
            assertEquals(480, recording.frames)
            assertSync(recording, 8)
        }
    }

    @Test fun `replay enorme com o anel cheio nao derruba quadro da gravacao`() {
        val clip = Media.clip(Codec.H264)
        val bytes = clip.samples.sumOf { it.data.size } + 1000
        // Cabem uns 4 s dos 60 pedidos: o anel vive cheio.
        Session("replay-cheio", replaySeconds = 60, memory = bytes * 2 / 3).use { s ->
            s.files.beforeWrite = { f, _, _ -> if (f.kind == VideoKind.REPLAY) Thread.sleep(3) }
            s.at(0.0) { beginRecording() }.at(6.1) { saveReplay() }.at(7.0) { saveReplay() }
                .video(clip).audio().run(pace = 8).end(8.0)
            val ends = List(3) { s.ended.poll(10, java.util.concurrent.TimeUnit.SECONDS)!! }
            assertNull(ends.first { it.first == VideoKind.RECORDING }.second)
            assertEquals(480, Probe(s.saved.first { it.kind == VideoKind.RECORDING }.uri).decode().frames)
            s.saved.filter { it.kind == VideoKind.REPLAY }.also { assertEquals(2, it.size) }.forEach {
                assertTrue(Probe(it.uri).decode().seconds > 2)
            }
        }
    }

    @Test fun `girar a tela fecha uma parte e abre outra`() {
        val wide = Media.clip(Codec.H264)
        val tall = Media.clip(Codec.H264, 180, 320)
        Session("giro", replaySeconds = 6).use { s ->
            s.at(0.0) { beginRecording() }.video(wide, until = 3.4).video(tall, from = 4.0, shift = -0.3).audio()
                .at(6.0) { saveReplay() }.run(until = 7.5).end(7.5)
            s.awaitEnd(VideoKind.REPLAY)
            assertNull(s.awaitEnd())
            val parts = s.saved.filter { it.kind == VideoKind.RECORDING }.map { Probe(it.uri).decode() }
            assertEquals(listOf("320", "180"), parts.map { it.video["width"] })
            near(3.7, parts[0].seconds, 0.001)
            near(3.8, parts[1].seconds, 0.001)
            near(3.7, parts[0].audioSeconds)
            near(3.6, parts[1].audioSeconds) // o som dos últimos 200 ms não chegou
            assertEquals(204, parts[0].frames)
            assertTrue("${parts[1].frames}", parts[1].frames in 224..228)
            assertEquals(4, parts[0].beeps().size)
            near(0.3, parts[1].beeps()[0], 0.016)
            near(7.5, s.output.stats.recordedUs / 1e6, 0.001)
            val replay = s.saved.filter { it.kind == VideoKind.REPLAY }.map { Probe(it.uri).decode() }
            assertEquals(listOf("320", "180"), replay.map { it.video["width"] })
            near(2.3, replay[1].seconds, 0.001)
        }
    }

    @Test fun `disco travado descarta quadros sem travar o encoder e conta quantos`() {
        val clip = Media.clip(Codec.H264)
        val total = clip.samples.sumOf { it.data.size }
        Session("travado", memory = total / 3).use { s ->
            val stuck = CountDownLatch(1)
            var first = true
            s.files.beforeWrite = { _, at, _ -> if (at > 0 && first) { first = false; stuck.await() } }
            s.at(0.0) { beginRecording() }.video(clip).audio()
            val began = System.nanoTime()
            s.run(until = 6.5)
            assertTrue("o encoder esperou o disco", System.nanoTime() - began < 2_000_000_000)
            val asked = s.keyframesAsked
            stuck.countDown()
            // Dá tempo de a escrita esvaziar o anel antes do quadro-chave seguinte.
            while (s.keyframesAsked == asked) Thread.sleep(5)
            s.video(clip, from = 7.0, latency = 0.0).run().end(8.0)
            val problem = s.awaitEnd()
            assertEquals(NoticeCode.FRAMES_LOST, problem?.code)
            val parts = s.saved.map { Probe(it.uri).decode() }
            val fed = clip.samples.count { it.timeUs + 30_000 <= 6_500_000 || it.timeUs >= 7_000_000 }
            assertEquals(fed, parts.sumOf { it.frames } + problem!!.detail.toInt())
            near(8.0, parts.sumOf { it.seconds }, 0.001)
        }
    }

    @Test fun `falha de escrita salva ate o ultimo fragmento bom`() {
        Session("falha").use { s ->
            s.files.beforeWrite = { f, at, _ -> if (f.writes == 9 || f.writes == 10) failing("disco") }
            s.at(0.0) { beginRecording() }.video(Media.clip(Codec.H264)).audio().run()
            assertEquals(NoticeCode.STOP_WRITE_FAILED, s.awaitEnd()?.code)
            assertEquals(NoticeCode.STOP_WRITE_FAILED, s.failures.single().code)
            // A primeira tentativa de fechar também falhou: o arquivo fica pendente para a recuperação.
            assertTrue(s.saved.isEmpty() && !s.files.all.single().discarded)
            val file = java.io.File(s.files.all.single().path.toString())
            assertNotNull(recover(file))
            assertTrue(Probe(file.path).decode().frames > 60)
        }
        Session("falha-uma").use { s ->
            s.files.beforeWrite = { f, _, _ -> if (f.writes == 9) failing("disco") }
            s.at(0.0) { beginRecording() }.video(Media.clip(Codec.H264)).audio().run()
            assertEquals(NoticeCode.STOP_WRITE_FAILED, s.awaitEnd()?.code)
            val p = Probe(s.saved.single().uri).decode()
            assertTrue(p.frames > 60 && p.frames < 480)
        }
        Session("falha-cedo").use { s ->
            s.files.beforeWrite = { _, _, _ -> failing("disco") }
            s.at(0.0) { beginRecording() }.video(Media.clip(Codec.H264)).run()
            assertEquals(NoticeCode.STOP_WRITE_FAILED, s.awaitEnd()?.code)
            assertTrue(s.files.all.single().discarded)
        }
        Session("falha-publicar").use { s ->
            s.files.beforePublish = { failing("MediaStore") }
            s.at(0.0) { beginRecording() }.video(Media.clip(Codec.H264)).run().end(8.0)
            assertEquals(NoticeCode.STOP_WRITE_FAILED, s.awaitEnd()?.code)
            assertEquals(480, Probe(s.files.all.single().path.toString()).decode().frames)
        }
    }

    @Test fun `pouco espaco para a gravacao com folga`() {
        Session("espaco").use { s ->
            s.files.free = { (203L shl 20) - s.files.all.sumOf { it.size * 8 } }
            s.at(0.0) { beginRecording() }.video(Media.clip(Codec.H264)).run()
            assertEquals(NoticeCode.STOP_LOW_SPACE, s.awaitEnd()?.code)
            assertEquals(NoticeCode.STOP_LOW_SPACE, s.failures.single().code)
            assertTrue(Probe(s.saved.single().uri).decode().frames >= 60)
        }
    }

    @Test fun `replay sem espaco diz que falta espaco`() {
        Session("replay-espaco", replaySeconds = 15).use { s ->
            s.files.free = { 100L shl 20 }
            s.at(4.0) { saveReplay() }.video(Media.clip(Codec.H264)).run()
            assertEquals(NoticeCode.REPLAY_LOW_SPACE, s.awaitEnd(VideoKind.REPLAY)?.code)
            assertTrue(s.saved.isEmpty() && s.failures.isEmpty())
        }
    }

    @Test fun `sem quadros avisa e nao deixa arquivo`() {
        Session("vazio", replaySeconds = 15).use { s ->
            s.at(0.0) { beginRecording() }.audio(until = 2.0).at(1.0) { saveReplay() }.run().end(2.3)
            assertEquals(NoticeCode.REPLAY_EMPTY, s.awaitEnd(VideoKind.REPLAY)?.code)
            assertEquals(NoticeCode.EMPTY_RECORDING, s.awaitEnd()?.code)
            assertTrue(s.files.all.isEmpty())
        }
    }

    @Test fun `gravar de novo na mesma sessao e fechar com tudo pendente`() {
        val s = Session("de-novo", replaySeconds = 4)
        s.video(Media.clip(Codec.H264)).audio()
            .at(0.5) { beginRecording() }.at(2.5) { endRecording() }
            .at(2.6) { beginRecording() }.at(4.5) { pauseRecording() }
            .at(5.0) { endRecording() }.at(5.5) { beginRecording() }.at(7.6) { saveReplay() }.run(until = 7.9)
        s.close()
        val kinds = generateSequence { s.ended.poll() }.toList()
        assertEquals(4, kinds.size)
        assertTrue(kinds.all { it.second == null })
        val seconds = s.saved.filter { it.kind == VideoKind.RECORDING }.map { Probe(it.uri).decode().seconds }
        near(1.5, seconds[0], 0.001)
        near(1.5, seconds[1], 0.001)
        near(1.85, seconds[2], 0.1)
        assertEquals(4, s.saved.size)
        s.close()
    }

    @Test fun `replay atropelado pelo anel avisa em vez de travar a escrita`() {
        val clip = Media.clip(Codec.H264)
        Session("atropelado", replaySeconds = 4, memory = clip.samples.sumOf { it.data.size } * 45 / 100).use { s ->
            val create = CountDownLatch(1)
            val publish = CountDownLatch(1)
            val creating = CountDownLatch(1)
            val publishing = CountDownLatch(1)
            s.files.onCreate = { if (it == VideoKind.REPLAY) { creating.countDown(); create.await() } }
            s.files.beforePublish = { if (it.kind == VideoKind.RECORDING) { publishing.countDown(); publish.await() } }
            s.at(0.0) { beginRecording() }.at(3.0) { saveReplay() }.at(3.1) { creating.await() }
                .at(3.6) { endRecording(); create.countDown(); publishing.await() }
                .video(clip).run(pace = 20)
            publish.countDown()
            assertNull(s.awaitEnd())
            assertEquals(NoticeCode.REPLAY_FAILED, s.awaitEnd(VideoKind.REPLAY)?.code)
            assertEquals(1, s.saved.size)
        }
    }

    /** Comandos ao acaso, disco de velocidade variável, giros e anel apertado: tudo que sai precisa abrir e bater. */
    @Test fun `sessoes aleatorias terminam com arquivos bons`() {
        val wide = Media.clip(Codec.H264)
        val tall = Media.clip(Codec.H264, 180, 320)
        for (seed in 0 until (System.getenv("LUME_SEEDS") ?: "5").toInt()) {
            val random = Random(seed)
            val memory = wide.samples.sumOf { it.data.size } / random.nextInt(1, 6)
            Session("acaso-$seed", replaySeconds = if (random.nextBoolean()) 4 else 0, memory = memory).use { s ->
                val disk = Random(-seed - 1) // outra thread
                s.files.beforeWrite = { _, _, _ -> if (disk.nextInt(4) == 0) Thread.sleep(disk.nextLong(30)) }
                val turn = random.nextInt(2, 7)
                s.video(wide, until = turn - random.nextDouble(0.5)).video(tall, from = turn.toDouble())
                if (random.nextInt(4) > 0) s.audio(from = random.nextInt(2) + random.nextDouble(0.2, 0.9))
                repeat(random.nextInt(3, 12)) {
                    val at = random.nextDouble(7.8)
                    when (random.nextInt(5)) {
                        0 -> s.at(at) { pauseRecording() }
                        1 -> s.at(at) { resumeRecording() }
                        2 -> s.at(at) { endRecording(); beginRecording() }
                        3 -> s.at(at) { saveReplay() }
                        4 -> s.at(at) { beginRecording() }
                    }
                }
                s.at(0.0) { beginRecording() }.run(until = 8.0, pace = random.nextInt(10, 40))
                s.close()
                // Com a máquina ocupada e o anel apertado, um replay pode ser atropelado inteiro.
                val problems = s.ended.mapNotNull { it.second }
                    .filter { it.code != NoticeCode.REPLAY_FAILED || "descartou" !in it.detail }.map { it.code }.toSet()
                assertTrue("$seed: $problems", problems.all { it in setOf(NoticeCode.FRAMES_LOST, NoticeCode.EMPTY_RECORDING, NoticeCode.REPLAY_EMPTY) })
                assertTrue("$seed", s.failures.isEmpty() && s.files.all.all { it.published || it.discarded })
                for (v in s.saved) {
                    val p = Probe(v.uri).decode()
                    assertEquals("$seed", v.durationMs / 1000.0, p.seconds, 0.002)
                    assertTrue("$seed: som ${p.audioSeconds} em ${p.seconds}", p.audioSeconds <= p.seconds + 0.04)
                    if (NoticeCode.FRAMES_LOST in problems || p.audio == null) continue
                    val beeps = p.beeps()
                    for (f in p.flashes()) {
                        // Na emenda de um trecho o AAC mistura o quadro anterior: até 11 + 21 ms no começo do bipe. Um clarão na borda de um trecho pode não ter o bipe, e vice-versa.
                        val nearest = beeps.minByOrNull { abs(it - f) } ?: continue
                        assertTrue("$seed ${v.name}: clarão $f, bipes $beeps", abs(nearest - f) !in 0.034..0.3)
                    }
                }
            }
        }
    }

    @Test fun `receber amostras nao aloca`() {
        val clip = Media.clip(Codec.H264)
        val threads = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        Session("alocacao", replaySeconds = 15).use { s ->
            s.output.onFormat(clip.format)
            s.output.onFormat(Media.audioFormat)
            s.output.beginRecording()
            val direct = clip.samples.map { v -> ByteBuffer.allocateDirect(v.data.size).also { it.put(v.data); it.flip() } }
            fun feed(round: Int) {
                for (i in direct.indices) {
                    val time = Session.START + round * 8_000_000L + clip.samples[i].timeUs
                    s.output.onSample(TrackKind.VIDEO, direct[i], time, clip.samples[i].key)
                    s.output.onSample(TrackKind.AUDIO, direct[i], time, true)
                }
            }
            feed(0)
            val me = Thread.currentThread().threadId()
            val before = threads.getThreadAllocatedBytes(me)
            for (round in 1..10) feed(round)
            val perSample = (threads.getThreadAllocatedBytes(me) - before) / (direct.size * 20.0)
            assertTrue("$perSample bytes por amostra", perSample < 2)
        }
    }

    companion object {
        fun recover(file: java.io.File): Mp4Recovered? {
            val f = LoggedFile(file.readBytes())
            return Mp4Recovery(f).run().also { file.writeBytes(f.bytes()) }
        }
    }
}
