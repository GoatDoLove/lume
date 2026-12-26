package lume.app.capture

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.os.Handler
import android.util.Size
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import lume.core.Codec
import lume.core.EncoderCaps
import lume.core.Notice
import lume.core.NoticeCode
import lume.core.Orientation
import lume.core.SampleSink
import lume.core.Settings
import lume.core.TrackFormat
import lume.core.TrackKind
import lume.core.VideoColor
import lume.core.VideoPlan
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.FutureTask

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = android.app.Application::class)
class VideoEngineTest {
    private val log = mutableListOf<String>()
    private val times = mutableListOf<Long>()
    private val failures = mutableListOf<Notice>()

    private val sink = object : SampleSink {
        override fun onFormat(format: TrackFormat) {
            format as TrackFormat.Video
            log += "${format.codec} ${format.width}x${format.height}"
        }

        override fun onSample(kind: TrackKind, data: ByteBuffer, ptsUs: Long, keyframe: Boolean) {
            val text = ByteArray(data.remaining()).also(data::get).decodeToString()
            log += if (keyframe) "$text*" else text
            times += ptsUs
        }
    }

    private inner class FakeEncoder(val plan: VideoPlan, val events: EncoderEvents) : VideoEncoder {
        override val surface = Surface(SurfaceTexture(false))
        val buffers = mutableListOf<ByteBuffer>()
        val released = mutableListOf<Int>()
        var closed = false
        @Volatile var ended = false
        var suspended = false
        var keyframes = 0
        var broken = false

        private fun use() {
            check(!closed) { "usado depois de fechado" }
            check(!broken) { "encoder caiu" }
        }

        override fun buffer(index: Int) = use().run { buffers[index] }
        override fun release(index: Int) = use().run { released += index }
        override fun requestKeyframe() = use().run { keyframes++; Unit }
        override fun suspend(suspended: Boolean) = use().run { this@FakeEncoder.suspended = suspended }
        override fun signalEnd() = use().run { ended = true }
        override fun close() {
            assertFalse("fechado duas vezes", closed)
            closed = true
        }

        fun config() = onVideo { events.onConfig(byteArrayOf(1, 2, 3), VideoColor.BT709) }
        fun frame(text: String, ptsUs: Long, flags: Int = 0) = onVideo {
            // Com deslocamento, como os encoders de verdade às vezes entregam.
            buffers += ByteBuffer.wrap("..$text....".toByteArray())
            events.onOutput(buffers.size - 1, MediaCodec.BufferInfo().apply { set(2, text.length, ptsUs, flags) })
        }

        fun end() = onVideo {
            buffers += ByteBuffer.allocate(0)
            val info = MediaCodec.BufferInfo().apply { set(0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM) }
            events.onOutput(buffers.size - 1, info)
        }

        fun fail() = onVideo { broken = true; events.onError(IllegalStateException("caiu")) }
    }

    private inner class FakePlatform : VideoPlatform {
        var size = Size(1080, 2400)
        val opened = mutableListOf<FakeEncoder>()
        val screens = mutableListOf<String>()
        /** O que a tela virtual alimenta agora. */
        var target: VideoEncoder? = null
        var maxOpen = Int.MAX_VALUE
        var refused = setOf<String>()
        var changed: ((Size?) -> Unit)? = null
        var available = listOf(caps("hevc", Codec.HEVC), caps("avc", Codec.H264))

        val alive get() = opened.count { !it.closed }

        override fun encoders() = available
        override fun screenSize() = size
        override fun openEncoder(plan: VideoPlan, handler: Handler, events: EncoderEvents): VideoEncoder {
            require(plan.encoder !in refused) { "recusado" }
            check(alive < maxOpen) { "sem recursos" }
            return FakeEncoder(plan, events).also(opened::add)
        }

        override fun createScreen(width: Int, height: Int, encoder: VideoEncoder, handler: Handler): VideoScreen {
            assertTrue("só uma tela virtual por projeção", screens.isEmpty())
            screens += "${width}x$height"
            target = encoder
            return object : VideoScreen {
                override fun switchTo(width: Int, height: Int, encoder: VideoEncoder) {
                    assertFalse("tela ligada a encoder fechado", (encoder as FakeEncoder).closed)
                    screens += "${width}x$height"
                    target = encoder
                }
                override fun detach() {
                    screens += "desliga"
                    target = null
                }
                override fun attach(encoder: VideoEncoder) {
                    assertFalse("tela ligada a encoder fechado", (encoder as FakeEncoder).closed)
                    screens += "liga"
                    target = encoder
                }
                override fun release() { screens += "solta" }
            }
        }

        override fun watch(handler: Handler, changed: (Size?) -> Unit): AutoCloseable {
            this.changed = changed
            return AutoCloseable { this.changed = null }
        }
    }

    private fun caps(name: String, codec: Codec) = EncoderCaps(name, codec, true, 100_000_000, 2, 2, true) { _, _, _ -> true }

    private val platform = FakePlatform()
    private var settings = Settings()
    private val engine by lazy { VideoEngine(settings, platform, {}, failures::add) }

    private fun onVideo(block: () -> Unit) {
        val task = FutureTask(block, Unit)
        engine.handler.post(task)
        task.get()
    }

    /** Deixa passar [ms] na thread do vídeo. */
    private fun pass(ms: Long) = shadowOf(engine.handler.looper).idleFor(Duration.ofMillis(ms))

    private fun rotate(size: Size = Size(platform.size.height, platform.size.width)) {
        platform.size = size
        onVideo { platform.changed!!(null) }
    }

    private fun begin(): FakeEncoder {
        engine.prepare()
        engine.start(sink)
        return platform.opened.last().also { it.config() }
    }

    /** stop() espera o fim do encoder; aqui o prazo do relógio falso é que o encerra. */
    private fun stop() {
        val closing = Thread { engine.stop() }.apply { start() }
        while (closing.isAlive) {
            if (engine.handler.looper.thread.isAlive) runCatching { pass(100) }
            closing.join(5)
        }
    }

    @After fun nothingLeaks() {
        stop()
        assertEquals("encoders abertos no fim", 0, platform.alive)
    }

    @Test fun `entrega formato e quadros com tempos crescentes`() {
        val e = begin()
        e.frame("a", 1000, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        e.frame("b", 1000)
        e.frame("c", 900)
        e.frame("d", 5000)
        assertEquals(listOf("HEVC 1080x2400", "a*", "b", "c", "d"), log)
        assertEquals(listOf(1000L, 1001L, 1002L, 5000L), times)
        assertEquals(listOf(0, 1, 2, 3), e.released)
    }

    @Test fun `configuracao antes de haver saida fica guardada`() {
        engine.prepare()
        platform.opened.single().config()
        assertTrue(log.isEmpty())
        engine.start(sink)
        assertEquals(listOf("HEVC 1080x2400"), log)
    }

    @Test fun `configuracao que so vem como amostra tambem vale`() {
        engine.prepare()
        engine.start(sink)
        val e = platform.opened.single()
        e.frame("sps", 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
        e.frame("a", 10, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        assertEquals(listOf("HEVC 1080x2400", "a*"), log)
    }

    @Test fun `ao girar, o antigo termina antes de o novo aparecer`() {
        val old = begin()
        old.frame("a", 10, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        rotate()
        assertEquals("espera a tela assentar", 1, platform.opened.size)
        pass(250)
        val new = platform.opened.last()
        assertTrue(old.ended && new !== old)
        new.config()
        new.frame("x", 30, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        old.frame("b", 20)
        new.frame("y", 40)
        old.end()
        new.frame("z", 50)
        assertEquals(listOf("HEVC 1080x2400", "a*", "b", "HEVC 2400x1080", "x*", "y", "z"), log)
        assertEquals(listOf(10L, 20L, 30L, 40L, 50L), times)
        assertTrue(old.closed)
        assertEquals(listOf("1080x2400", "2400x1080"), platform.screens)
    }

    @Test fun `antigo que nao termina e largado no prazo`() {
        begin()
        rotate()
        pass(250)
        platform.opened.last().run { config(); frame("x", 30) }
        assertEquals(1, log.size)
        pass(500)
        assertEquals(listOf("HEVC 1080x2400", "HEVC 2400x1080", "x"), log)
        assertTrue(platform.opened.first().closed)
    }

    @Test fun `no fim, um encoder lento ainda entrega os ultimos quadros`() {
        val e = begin()
        e.frame("a", 10)
        val closing = Thread { engine.stop() }.apply { start() }
        while (!e.ended) Thread.sleep(1)
        pass(1_000)
        e.frame("b", 20)
        e.end()
        closing.join()
        assertEquals(listOf("HEVC 1080x2400", "a", "b"), log)
        assertTrue(e.closed)
    }

    @Test fun `giros rapidos nao acumulam encoders`() {
        begin()
        repeat(41) {
            rotate()
            pass(70)
            assertTrue("no máximo o atual e o que sai", platform.alive <= 2)
        }
        pass(2_000)
        assertEquals(1, platform.alive)
        val last = platform.opened.last()
        assertEquals(2400 to 1080, last.plan.width to last.plan.height)
        assertEquals("2400x1080", platform.screens.last())
        assertTrue(failures.isEmpty())
    }

    @Test fun `girar e voltar antes de assentar nao troca nada`() {
        begin()
        rotate()
        rotate()
        pass(1_000)
        assertEquals(1, platform.opened.size)
    }

    @Test fun `aparelho que so abre um encoder troca em sequencia`() {
        platform.maxOpen = 1
        val old = begin()
        rotate()
        pass(250)
        assertTrue(old.ended)
        assertEquals(1, platform.opened.size)
        old.end()
        val new = platform.opened.last()
        assertEquals("o mesmo encoder, sem descartá-lo", "hevc", new.plan.encoder)
        new.config()
        assertEquals(listOf("HEVC 1080x2400", "HEVC 2400x1080"), log)
        assertEquals("2400x1080", platform.screens.last())
    }

    @Test fun `orientacao fixa nao acompanha a tela`() {
        settings = Settings(orientation = Orientation.LANDSCAPE)
        begin()
        assertEquals(listOf("HEVC 2400x1080"), log)
        assertEquals(null, platform.changed)
    }

    @Test fun `captura de um app segue o tamanho dele`() {
        begin()
        onVideo { platform.changed!!(Size(1080, 1200)) }
        pass(250)
        assertEquals(1080 to 1200, platform.opened.last().plan.run { width to height })
    }

    @Test fun `encoder que recusa a configuracao da lugar ao proximo`() {
        platform.refused = setOf("hevc")
        assertEquals("avc", engine.prepare().encoder)
        platform.opened.single().config()
        platform.refused = setOf("hevc", "avc")
    }

    @Test fun `sem encoder lanca`() {
        platform.refused = setOf("hevc", "avc")
        assertThrows(NoEncoderException::class.java) { engine.prepare() }
        assertTrue(failures.isEmpty())
    }

    @Test fun `encoder que falha logo de cara e trocado por outro`() {
        begin().fail()
        val next = platform.opened.last()
        assertEquals("avc", next.plan.encoder)
        next.config()
        assertEquals(listOf("HEVC 1080x2400", "H264 1080x2400"), log)
        next.fail()
        assertEquals(listOf(NoticeCode.STOP_VIDEO_FAILED), failures.map { it.code })
        assertEquals("sem insistir depois de desistir", 2, platform.opened.size)
    }

    @Test fun `tropeco no meio da gravacao reabre o mesmo encoder`() {
        val e = begin()
        pass(20_000)
        e.fail()
        assertEquals(listOf("hevc", "hevc"), platform.opened.map { it.plan.encoder })
        assertTrue(failures.isEmpty())
    }

    @Test fun `novo encoder que falha durante a troca nao perde o fim do antigo`() {
        val old = begin()
        rotate()
        pass(250)
        platform.opened.last().run { config(); frame("x", 5); fail() }
        old.frame("b", 20)
        old.end()
        platform.opened.last().run { config(); frame("y", 40) }
        assertEquals(listOf("HEVC 1080x2400", "b", "H264 2400x1080", "y"), log)
    }

    @Test fun `pausa vale para o encoder que assume`() {
        val old = begin()
        engine.suspend(true)
        pass(0)
        assertTrue(old.suspended)
        rotate()
        pass(250)
        assertTrue(platform.opened.last().suspended)
        assertEquals("pausado, a tela virtual nem é composta", null, platform.target)
        engine.suspend(false)
        pass(0)
        assertEquals(platform.opened.last(), platform.target)
        assertFalse(platform.opened.last().suspended)
    }

    @Test fun `na volta da pausa o tempo nao recua para antes dela`() {
        val e = begin()
        e.frame("a", 1000)
        engine.suspend(true)
        val before = System.nanoTime() / 1000
        engine.suspend(false)
        pass(0)
        assertEquals(1, e.keyframes)
        e.frame("repetido", 101_000)
        assertTrue(times.last() >= before)
    }

    private val redraws get() = platform.screens.count { it == "desliga" }

    @Test fun `quadro-chave que vem logo nao mexe na tela`() {
        val e = begin()
        engine.requestKeyframe()
        pass(100)
        e.frame("a", 10, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        pass(2_000)
        assertEquals(0, redraws)
    }

    @Test fun `tela parada e redesenhada para o quadro-chave sair`() {
        val e = begin()
        engine.requestKeyframe()
        pass(149)
        assertEquals(0, redraws)
        pass(1)
        assertEquals("desligada até o sistema notar", null, platform.target)
        pass(50)
        assertEquals(e, platform.target)
        e.frame("a", 10, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        pass(5_000)
        assertEquals(listOf("1080x2400", "desliga", "liga"), platform.screens)
    }

    @Test fun `redesenha no maximo duas vezes por pedido`() {
        val e = begin()
        engine.requestKeyframe()
        pass(100)
        engine.requestKeyframe()
        pass(10_000)
        assertEquals(2, redraws)
        assertEquals(e, platform.target)
        engine.requestKeyframe()
        pass(150)
        assertEquals("pedido novo, tentativas novas", 3, redraws)
    }

    @Test fun `quadro-chave com a tela desligada nao a deixa assim`() {
        val e = begin()
        engine.requestKeyframe()
        pass(150)
        e.frame("a", 10, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        pass(5_000)
        assertEquals(e, platform.target)
        assertEquals(1, redraws)
    }

    @Test fun `voltar da pausa redesenha a tela parada, e pausado nao`() {
        begin()
        engine.suspend(true)
        engine.requestKeyframe()
        pass(5_000)
        assertEquals("só a própria pausa", 1, redraws)
        engine.suspend(false)
        pass(149)
        assertEquals(1, redraws)
        pass(1)
        assertEquals(2, redraws)
        engine.suspend(true)
        pass(5_000)
        assertEquals("o redesenho pendente não religa a tela na pausa", null, platform.target)
        assertEquals(3, redraws)
    }

    @Test fun `giro no meio do pedido cancela o redesenho`() {
        // O giro assenta com a tela ainda à espera, desligada ou recém-ligada.
        for (delay in listOf(0L, 60L, 110L, 160L, 210L)) {
            platform.screens.clear()
            platform.opened.lastOrNull()?.frame("k", 0, MediaCodec.BUFFER_FLAG_KEY_FRAME) ?: begin()
            val old = platform.opened.last()
            rotate()
            pass(delay)
            engine.requestKeyframe()
            pass(250 - delay)
            val new = platform.opened.last()
            assertTrue(new !== old)
            assertEquals("giro após $delay ms", new, platform.target)
            val before = platform.screens.toList()
            pass(100)
            engine.requestKeyframe()
            pass(300)
            assertEquals("a troca em andamento segue em paz", before, platform.screens)
            old.end()
            new.config()
            new.frame("k", 0, MediaCodec.BUFFER_FLAG_KEY_FRAME)
            pass(2_000)
            assertEquals(before, platform.screens)
        }
    }

    @Test fun `parar com a tela desligada nao a religa`() {
        val e = begin()
        engine.requestKeyframe()
        pass(150)
        val closing = Thread { engine.stop() }.apply { start() }
        while (!e.ended) Thread.sleep(1)
        pass(100)
        e.end()
        closing.join()
        assertEquals(listOf("1080x2400", "desliga", "solta"), platform.screens)
    }

    @Test fun `comando com o encoder caido nao derruba o app`() {
        val e = begin()
        onVideo { e.broken = true }
        engine.requestKeyframe()
        pass(0)
        assertEquals(2, platform.opened.size)
    }

    @Test fun `parar entrega os ultimos quadros e solta a tela`() {
        val e = begin()
        val closing = Thread { engine.stop() }.apply { start() }
        while (!e.ended) Thread.sleep(1)
        e.frame("fim", 10)
        e.end()
        closing.join()
        assertEquals(listOf("HEVC 1080x2400", "fim"), log)
        assertEquals(listOf("1080x2400", "solta"), platform.screens)
        assertEquals(null, platform.changed)
    }

    @Test fun `parar no meio de um giro termina os dois`() {
        val old = begin()
        rotate()
        pass(250)
        val new = platform.opened.last()
        new.config()
        new.frame("x", 30)
        val closing = Thread { engine.stop() }.apply { start() }
        old.frame("b", 20)
        old.end()
        while (!new.ended) Thread.sleep(1)
        new.frame("y", 40)
        new.end()
        closing.join()
        assertEquals(listOf("HEVC 1080x2400", "b", "HEVC 2400x1080", "x", "y"), log)
        assertEquals("solta", platform.screens.last())
    }

    @Test fun `tela inteira ignora o aviso de conteudo atrasado`() {
        val screen = Size(2400, 1080)
        assertEquals(screen, captureSize(screen, Size(1080, 2400)))
        assertEquals(screen, captureSize(screen, null))
        assertEquals(Size(500, 900), captureSize(screen, Size(500, 900)))
    }
}
