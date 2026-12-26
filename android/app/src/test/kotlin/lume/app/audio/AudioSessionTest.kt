package lume.app.audio

import android.media.AudioTimestamp
import androidx.test.ext.junit.runners.AndroidJUnit4
import lume.core.AAC_FRAMES
import lume.core.AudioSilence
import lume.core.NoticeCode
import lume.core.SampleSink
import lume.core.TrackFormat
import lume.core.TrackKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** A sessão com fontes e encoder de mentira, em tempo virtual: cada quadro da faixa é conferido. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = android.app.Application::class)
class AudioSessionTest {
    private val time = VirtualTime()
    private val conditions: MutableList<Pair<NoticeCode, Boolean>> = Collections.synchronizedList(mutableListOf())
    private val closed = AtomicInteger()
    private val sink = Sink()

    /** Entrega o tempo decorrido desde a abertura, como um AudioRecord. */
    private inner class FakeInput(
        override val channels: Int,
        @Volatile var value: Int,
        private val diesAfterMs: Long = Long.MAX_VALUE,
        private val delivers: Boolean = true,
    ) : PcmInput {
        override val bufferFrames = 9600

        @Volatile
        override var silenced = false
        val openedNs = time.now()
        private var given = 0L

        /** Fim do que já foi entregue. */
        val endNs get() = openedNs + given * 125_000 / 6

        override fun read(into: ShortArray): Int {
            val elapsed = time.now() - openedNs
            if (elapsed / 1_000_000 > diesAfterMs) return -6
            if (!delivers) return 0
            val n = minOf(elapsed * 6 / 125_000 - given, (into.size / channels).toLong()).toInt()
            into.fill(value.toShort(), 0, n * channels)
            given += n
            return n
        }

        override fun timestamp(stamp: AudioTimestamp): Boolean {
            stamp.framePosition = given
            stamp.nanoTime = endNs
            return true
        }

        override fun close() {
            closed.incrementAndGet()
        }
    }

    /** "Codifica" em PCM com o atraso de um encoder real: [DELAY] quadros antes do conteúdo, e o resto só no fim. */
    private inner class FakeEncoder(
        private val dieAt: Int = Int.MAX_VALUE,
        private val stuckAtEnd: Boolean = false,
        /** Um bloco dura 21 ms: acima disto o encoder não acompanha. */
        private val msPerBlock: Long = 0,
    ) : AudioEncoder {
        private var busyUntil = 0L
        private var stream = ShortArray(DELAY * 2)
        private var fed = 0
        private var ended = false
        private var configured = false
        var released = false

        override fun feed(pcm: ShortArray, ptsUs: Long): Boolean {
            check(!released)
            if (stream.size > pcm.size * 4 || time.now() < busyUntil) return false
            busyUntil = time.now() + msPerBlock * 1_000_000
            check(++fed <= dieAt) { "codec morreu" }
            stream += pcm
            return true
        }

        override fun drain(waitUs: Long, output: AudioEncoder.Output): Boolean {
            val block = AAC_FRAMES * 2
            if (ended && stream.size % block != 0) stream = stream.copyOf((stream.size / block + 1) * block)
            while (stream.size >= block) {
                if (!configured) output.onConfig(byteArrayOf(0x11, 0x90.toByte()), DELAY)
                configured = true
                val bytes = ByteBuffer.allocate(block * 2).order(ByteOrder.nativeOrder())
                bytes.asShortBuffer().put(stream, 0, block)
                stream = stream.copyOfRange(block, stream.size)
                output.onFrame(bytes)
            }
            if (ended && !stuckAtEnd) return true
            if (waitUs > 0) time.park(waitUs * 1000)
            return false
        }

        override fun end(): Boolean {
            ended = true
            return true
        }

        override fun release() {
            released = true
        }
    }

    /** Guarda a faixa como PCM, do jeito que um tocador a ouviria. */
    private class Sink : SampleSink {
        val formats = mutableListOf<TrackFormat.Audio>()
        val pts = mutableListOf<Long>()
        val pcm = mutableListOf<ShortArray>()

        /** Quadros AAC de silêncio, postos no lugar do encoder. */
        var fillers = 0

        @Volatile
        var closed = false

        @Synchronized
        override fun onFormat(format: TrackFormat) {
            check(!closed && pts.isEmpty())
            formats += format as TrackFormat.Audio
        }

        @Synchronized
        override fun onSample(kind: TrackKind, data: ByteBuffer, ptsUs: Long, keyframe: Boolean) {
            check(!closed && formats.isNotEmpty() && kind == TrackKind.AUDIO)
            pts += ptsUs
            pcm += ShortArray(AAC_FRAMES).also { left ->
                if (data.remaining() == AudioSession.SILENT_AAC.size) {
                    fillers++
                } else {
                    val stereo = data.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
                    for (i in left.indices) left[i] = stereo.get(2 * i)
                }
            }
        }

        fun assertContinuous() {
            for (k in pts.indices) {
                val exact = pts[0] + k * AAC_FRAMES * 1_000_000L / 48_000
                assertTrue("amostra $k em ${pts[k]}, esperado $exact", abs(pts[k] - exact) <= 1)
            }
        }

        private fun frame(ns: Long) = ((ns / 1000 - pts[0]) * 48 / 1000).toInt()

        /** Cada quadro entre os dois instantes vale [value], salvo [slack] nas pontas. */
        fun assertSound(fromNs: Long, toNs: Long, value: Int, slack: Int = 2) {
            val to = frame(toNs) - slack
            assertTrue("a faixa acaba antes: ${pts.size} amostras", to <= pcm.size * AAC_FRAMES)
            for (f in frame(fromNs) + slack until to) {
                val got = pcm[f / AAC_FRAMES][f % AAC_FRAMES].toInt()
                if (got != value) throw AssertionError("quadro $f de ${pcm.size * AAC_FRAMES}: $got, esperado $value")
            }
        }

        fun assertSilentAfter(ns: Long) {
            for (f in frame(ns) + 2 until pcm.size * AAC_FRAMES) assertEquals(0, pcm[f / AAC_FRAMES][f % AAC_FRAMES].toInt())
        }
    }

    private fun session(
        game: PcmOpener?,
        mic: PcmOpener?,
        volume: Int = 100,
        // Prazos reais só contam para quem trava de propósito.
        waits: AudioWaits = AudioWaits(60_000, 60_000, 60_000),
        encoder: () -> AudioEncoder = { FakeEncoder() },
    ) = AudioSession(game, mic, volume, encoder, sink, AudioSilence(silenceFrames = 24_000), time, waits) { code, on ->
        conditions += code to on
    }

    /** Roda, para e confere o que vale sempre. Devolve o instante da parada. */
    private fun AudioSession.runFor(ms: Long): Long {
        assertTrue(start())
        time.advance(ms)
        return finish()
    }

    private fun AudioSession.finish(): Long {
        val stopped = time.now()
        stop()
        sink.closed = true
        stop()
        assertEquals(1, sink.formats.size)
        sink.assertContinuous()
        sink.assertSilentAfter(stopped)
        val end = sink.pts.last() + AAC_FRAMES * 1_000_000L / 48_000
        assertTrue("acaba ${stopped / 1000 - end} us antes da parada", end >= stopped / 1000)
        assertNoThreads()
        return stopped
    }

    private fun assertNoThreads() = assertTrue(time.allEnded())

    /** Tudo o que tocou até a parada está na faixa e no lugar, qualquer que seja a fase do bloco AAC. */
    @Test fun `o fim nao se perde em nenhuma fase`() {
        for (ms in 300L..322L) {
            lateinit var game: FakeInput
            AudioSessionTest().run {
                val opener = PcmOpener { FakeInput(2, 1000).also { game = it } }
                val stopped = session(opener, null).runFor(ms)
                this.sink.assertSound(game.openedNs, stopped, 1000, FADE)
                this.sink.assertSound(stopped - 50_000_000, stopped, 1000)
            }
        }
    }

    @Test fun `mistura as duas fontes em uma faixa continua`() {
        val stopped = session({ FakeInput(2, 1000) }, { FakeInput(1, 100) }, 200).runFor(1200)
        assertArrayEquals(byteArrayOf(0x11, 0x90.toByte()), sink.formats[0].config)
        sink.assertSound(stopped - 1_190_000_000, stopped, 1200)
        assertEquals(emptyList<Any>(), conditions)
        assertEquals(2, closed.get())
    }

    @Test fun `fonte calada nao interrompe a faixa`() {
        val stopped = session({ FakeInput(2, 0, delivers = false) }, null).runFor(5_000)
        sink.assertSound(stopped - 5_000_000_000, stopped, 0)
        assertEquals(0, sink.fillers)
        assertEquals(1, closed.get())
    }

    @Test fun `uma fonte que nao abre vira aviso e a outra segue`() {
        val tries = AtomicInteger()
        lateinit var game: FakeInput
        val stopped = session(
            { if (tries.incrementAndGet() < 3) throw IOException("ocupado") else FakeInput(2, 1000).also { game = it } },
            { FakeInput(1, 100) },
        ).runFor(1800)
        assertEquals(
            listOf(NoticeCode.GAME_AUDIO_UNAVAILABLE to true, NoticeCode.GAME_AUDIO_UNAVAILABLE to false),
            conditions,
        )
        // Esperas de 250 e 500 ms.
        assertEquals(1050L, (stopped - game.openedNs) / 1_000_000)
        sink.assertSound(stopped - 1_790_000_000, game.openedNs, 100)
        sink.assertSound(game.openedNs, stopped, 1100, FADE)
    }

    @Test fun `sem nenhuma fonte devolve falso e nao sobra nada`() {
        val encoder = FakeEncoder()
        val s = session({ throw SecurityException("não") }, { throw IOException("não") }) { encoder }
        assertFalse(s.start())
        s.stop()
        assertNoThreads()
        assertEquals(setOf(NoticeCode.GAME_AUDIO_UNAVAILABLE to true, NoticeCode.MIC_UNAVAILABLE to true), conditions.toSet())
        assertTrue(encoder.released)
        assertTrue(sink.formats.isEmpty() && sink.pts.isEmpty())
        assertFalse(session(null, null).start())
    }

    @Test fun `encoder que nao abre devolve falso e fecha as fontes`() {
        val opens = AtomicInteger()
        val s = session({ FakeInput(2, 1).also { opens.incrementAndGet() } }, null) { throw IOException("sem AAC") }
        assertFalse(s.start())
        assertNoThreads()
        assertEquals(opens.get(), closed.get())
        assertEquals(listOf(NoticeCode.AUDIO_FAILED to true), conditions)
    }

    @Test fun `fonte que morre reabre sem furar a faixa`() {
        val inputs = mutableListOf<FakeInput>()
        val stopped = session(
            { FakeInput(2, 1000, if (inputs.isEmpty()) 400 else Long.MAX_VALUE).also { inputs += it } },
            null,
        ).runFor(1500)
        assertEquals(2, inputs.size)
        assertEquals(2, closed.get())
        // Voltou na primeira tentativa: nem chega a avisar.
        assertEquals(emptyList<Any>(), conditions)
        sink.assertSound(inputs[0].openedNs, inputs[0].endNs, 1000, FADE)
        sink.assertSound(inputs[0].endNs, inputs[1].openedNs, 0)
        sink.assertSound(inputs[1].openedNs, stopped, 1000, FADE)
        val hole = (inputs[1].openedNs - inputs[0].endNs) / 1_000_000
        assertTrue("$hole ms", hole in 250..330)
    }

    @Test fun `encoder que morre volta e o buraco vira silencio`() {
        val opens = mutableListOf<Long>()
        val stopped = session({ FakeInput(2, 1000) }, null) {
            opens += time.now()
            FakeEncoder(dieAt = if (opens.size == 1) 20 else Int.MAX_VALUE)
        }.runFor(1500)
        assertEquals(2, opens.size)
        assertEquals(listOf(NoticeCode.AUDIO_FAILED to true, NoticeCode.AUDIO_FAILED to false), conditions)
        // 250 ms de espera, mais o que o encoder morto levou consigo.
        assertTrue("${sink.fillers} quadros de silêncio", sink.fillers in 11..18)
        // O encoder novo pega o som de 200 ms antes (o atraso do mixador), menos o seu próprio começo.
        sink.assertSound(opens[1] - 140_000_000, stopped, 1000)
    }

    @Test fun `encoder que para de aceitar som e trocado`() {
        val made = mutableListOf<FakeEncoder>()
        val stuck = object : AudioEncoder {
            override fun feed(pcm: ShortArray, ptsUs: Long) = false
            override fun drain(waitUs: Long, output: AudioEncoder.Output) = false
            override fun end() = false
            override fun release() = Unit
        }
        val opens = AtomicInteger()
        val s = session({ FakeInput(2, 1000) }, null) {
            if (opens.incrementAndGet() == 1) stuck else FakeEncoder().also { made += it }
        }
        assertTrue(s.start())
        time.advance(900)
        assertEquals(emptyList<Any>(), conditions)
        time.advance(2000)
        val stopped = s.finish()
        assertEquals(1, made.size)
        assertEquals(listOf(NoticeCode.AUDIO_FAILED to true, NoticeCode.AUDIO_FAILED to false), conditions)
        sink.assertSound(stopped - 1_000_000_000, stopped, 1000)
    }

    @Test fun `encoder lento demais avisa e nao deixa a faixa muda nem curta`() {
        // O emulador do Android 11 sem processador livre: a faixa saía muda, 8 s mais curta que o vídeo e sem aviso.
        val stopped = session({ FakeInput(2, 1000) }, null) { FakeEncoder(msPerBlock = 34) }.runFor(12_000)
        assertTrue("$conditions", (NoticeCode.AUDIO_FAILED to true) in conditions)
        val heard = sink.pcm.count { it[AAC_FRAMES / 2].toInt() == 1000 }
        assertTrue("$heard de ${sink.pcm.size} quadros com som", heard > sink.pcm.size * 2 / 5)
        val end = sink.pts.last() * 1000 + AAC_FRAMES * 125_000L / 6
        assertTrue("acaba ${(stopped - end) / 1_000_000} ms antes", end >= stopped)
    }

    @Test fun `jogo mudo avisa e o aviso some com o som`() {
        lateinit var game: FakeInput
        val s = session({ FakeInput(2, 0).also { game = it } }, { FakeInput(1, 5000) })
        assertTrue(s.start())
        // Neste teste o limite é de meio segundo.
        time.advance(400)
        assertEquals(emptyList<Any>(), conditions)
        time.advance(250)
        assertEquals(listOf(NoticeCode.GAME_AUDIO_SILENT to true), conditions)
        game.value = 3000
        time.advance(400)
        assertEquals(listOf(NoticeCode.GAME_AUDIO_SILENT to true, NoticeCode.GAME_AUDIO_SILENT to false), conditions)
        s.finish()
    }

    @Test fun `microfone silenciado avisa e volta`() {
        lateinit var mic: FakeInput
        val s = session(null, { FakeInput(1, 0).also { mic = it } })
        assertTrue(s.start())
        time.advance(100)
        mic.silenced = true
        time.advance(50)
        assertEquals(listOf(NoticeCode.MIC_SILENCED to true), conditions)
        mic.silenced = false
        time.advance(50)
        assertEquals(listOf(NoticeCode.MIC_SILENCED to true, NoticeCode.MIC_SILENCED to false), conditions)
        s.finish()
    }

    @Test fun `microfone aberto que nao entrega nada e reaberto com aviso`() {
        val opens = AtomicInteger()
        val stopped = session(null, { FakeInput(1, 100, delivers = opens.incrementAndGet() > 1) }).runFor(4_000)
        assertEquals(2, opens.get())
        assertEquals(listOf(NoticeCode.MIC_UNAVAILABLE to true, NoticeCode.MIC_UNAVAILABLE to false), conditions)
        sink.assertSound(stopped - 500_000_000, stopped, 100)
    }

    @Test fun `abertura presa nao segura o inicio nem a parada`() {
        val release = CountDownLatch(1)
        val s = session(
            { time.outside { release.await() }; throw IOException("tarde demais") },
            { FakeInput(1, 100) },
            // A parada tem de passar com prazo curto só para a fonte presa.
            waits = AudioWaits(openMs = 60_000, stopMs = 60_000, sourceMs = 300),
        )
        assertTrue(s.start())
        time.advance(500)
        val stopped = time.now()
        s.stop()
        sink.closed = true
        sink.assertContinuous()
        sink.assertSound(stopped - 490_000_000, stopped, 100)
        assertEquals(emptyList<Any>(), conditions)
        release.countDown()
    }

    @Test fun `todas as aberturas presas ainda dao uma faixa`() {
        val release = CountDownLatch(1)
        val s = session({ time.outside { release.await() }; FakeInput(2, 1000) }, null, waits = AudioWaits(50, 60_000, 60_000))
        assertTrue(s.start())
        time.advance(300)
        release.countDown()
        while (sink.pcm.none { 1000.toShort() in it }) time.advance(50)
        s.finish()
    }

    @Test fun `encoder preso no fim nao prende a parada`() {
        val s = session({ FakeInput(2, 1000) }, null) { FakeEncoder(stuckAtEnd = true) }
        assertTrue(s.start())
        time.advance(200)
        val began = time.now()
        s.stop()
        assertNoThreads()
        assertTrue(time.now() - began in 2_000_000_000L..2_100_000_000L)
        assertEquals(listOf(NoticeCode.AUDIO_FAILED to true), conditions)
    }

    private companion object {
        /** Atraso do encoder do Android. */
        const val DELAY = 1600

        /** O som entra em rampa de 2 ms depois de um buraco. */
        const val FADE = 100
    }
}
