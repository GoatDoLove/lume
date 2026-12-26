package lume.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class VideoPlannerTest {
    private fun caps(
        codec: Codec,
        hardware: Boolean = true,
        vbr: Boolean = true,
        align: Int = 2,
        maxBitrate: Int = 200_000_000,
        name: String = "$codec-$hardware-$vbr",
        supports: (Int, Int, Int) -> Boolean = { _, _, _ -> true },
    ) = EncoderCaps(name, codec, hardware, maxBitrate, align, align, vbr, supports)

    private val h264 = caps(Codec.H264)
    private val hevc = caps(Codec.HEVC)
    private val av1 = caps(Codec.AV1)
    private val software = caps(Codec.H264, hardware = false)

    private fun plan(settings: Settings = Settings(), w: Int = 1080, h: Int = 2400, vararg encoders: EncoderCaps) =
        planVideo(settings, w, h, encoders.toList())!!

    private fun VideoPlan.size() = width to height

    @Test fun `automatico usa hevc no tamanho e na orientacao da tela`() {
        val p = plan(encoders = arrayOf(h264, av1, hevc))
        assertEquals(Codec.HEVC, p.codec)
        assertEquals(1080 to 2400, p.size())
        assertEquals(60, p.fps)
        assertTrue(p.vbr && p.hardware)
        assertFalse(p.reduced)
        assertEquals(2400 to 1080, plan(w = 2400, h = 1080, encoders = arrayOf(hevc)).size())
    }

    @Test fun `orientacao fixa ignora como a tela esta`() {
        for ((w, h) in listOf(1080 to 2400, 2400 to 1080)) {
            assertEquals(2400 to 1080, plan(Settings(orientation = Orientation.LANDSCAPE), w, h, hevc).size())
            assertEquals(1080 to 2400, plan(Settings(orientation = Orientation.PORTRAIT), w, h, hevc).size())
        }
    }

    @Test fun `reduz mantendo a proporcao e nunca amplia`() {
        assertEquals(1080 to 2340, plan(w = 1440, h = 3120, encoders = arrayOf(hevc)).size())
        assertEquals(720 to 1600, plan(Settings(resolution = Resolution.P720), encoders = arrayOf(hevc)).size())
        assertEquals(1440 to 3120, plan(Settings(resolution = Resolution.NATIVE), 1440, 3120, hevc).size())
        val small = plan(w = 720, h = 1600, encoders = arrayOf(hevc))
        assertEquals(720 to 1600, small.size())
        assertFalse("tela menor que o pedido não é recuo", small.reduced)
    }

    @Test fun `qualquer tela sai alinhada, dentro dela e na proporcao`() {
        for (align in listOf(1, 2, 8, 16)) for (w in 700..1500 step 37) for (h in 1200..3300 step 53) {
            for (resolution in Resolution.entries) {
                val p = plan(Settings(resolution = resolution), w, h, caps(Codec.HEVC, align = align))
                val a = max(2, align)
                assertTrue("$w×$h/$align → ${p.size()}", p.width % a == 0 && p.height % a == 0)
                val (long, short) = max(p.width, p.height) to min(p.width, p.height)
                assertTrue(long <= max(w, h) && short <= min(w, h))
                val ideal = short.toDouble() * max(w, h) / min(w, h)
                assertTrue("$w×$h/$align → ${p.size()}", abs(long - ideal) <= a)
            }
        }
    }

    @Test fun `hevc sem vbr perde para h264 mas ganha de software`() {
        val cqOnly = caps(Codec.HEVC, vbr = false)
        assertEquals(Codec.H264, plan(encoders = arrayOf(cqOnly, h264)).codec)
        assertEquals(Codec.HEVC, plan(encoders = arrayOf(cqOnly, software)).codec)
        assertEquals("o do mesmo codec com VBR vem antes", hevc.name, plan(encoders = arrayOf(cqOnly, hevc)).encoder)
    }

    @Test fun `av1 so quando pedido e em hardware`() {
        assertEquals(Codec.H264, plan(encoders = arrayOf(av1, h264)).codec)
        val asked = Settings(codec = Codec.AV1)
        assertEquals(Codec.AV1, plan(asked, encoders = arrayOf(hevc, av1)).codec)
        val fallback = plan(asked, encoders = arrayOf(hevc, h264, caps(Codec.AV1, hardware = false)))
        assertEquals(Codec.HEVC, fallback.codec)
        assertTrue(fallback.reduced)
    }

    @Test fun `codec pedido vale, e trocar no automatico nao e recuo`() {
        assertEquals(Codec.H264, plan(Settings(codec = Codec.H264), encoders = arrayOf(hevc, h264)).codec)
        assertTrue(plan(Settings(codec = Codec.HEVC), encoders = arrayOf(h264)).reduced)
        assertFalse(plan(encoders = arrayOf(h264)).reduced)
    }

    @Test fun `cede codec, depois fps, depois tamanho`() {
        val hevc30 = caps(Codec.HEVC) { _, _, fps -> fps <= 30 }
        assertEquals(Codec.H264 to 60, plan(encoders = arrayOf(hevc30, h264)).run { codec to fps })

        val h26430 = caps(Codec.H264) { _, _, fps -> fps <= 30 }
        val slow = plan(encoders = arrayOf(hevc30, h26430))
        assertEquals(listOf(Codec.HEVC, 30, 1080, true), listOf(slow.codec, slow.fps, slow.width, slow.reduced))
        assertEquals("HEVC 1080p 30", slow.describe())

        val hd = caps(Codec.H264) { w, h, _ -> max(w, h) <= 1920 }
        val narrow = plan(encoders = arrayOf(hd))
        assertEquals("aproveita o limite de 1920 numa tela comprida", 864 to 1920, narrow.size())
        assertTrue(narrow.reduced)
        assertEquals("H.264 864p 60", narrow.describe())
    }

    @Test fun `software so em ultimo caso e ate 720p30`() {
        val p = plan(encoders = arrayOf(software, caps(Codec.HEVC, hardware = false)))
        assertEquals(listOf(Codec.H264, 720, 1600, 30), listOf(p.codec, p.width, p.height, p.fps))
        assertTrue(p.reduced && !p.hardware)
        assertTrue(plan(encoders = arrayOf(software, caps(Codec.H264) { _, _, fps -> fps <= 30 })).hardware)
        val asked = Settings(resolution = Resolution.P720, fps = 30)
        assertFalse(plan(asked, encoders = arrayOf(software)).reduced)
    }

    @Test fun `sem encoder que sirva nao ha plano`() {
        assertNull(planVideo(Settings(), 1080, 2400, emptyList()))
        assertNull(planVideo(Settings(), 1080, 2400, listOf(caps(Codec.HEVC) { _, _, _ -> false })))
        assertNull(planVideo(Settings(), 1080, 2400, listOf(caps(Codec.HEVC, hardware = false))))
        assertNull(planVideo(Settings(), 0, 2400, listOf(hevc)))
    }

    @Test fun `bitrate segue qualidade, tamanho, fps e codec`() {
        fun rate(s: Settings, e: EncoderCaps = h264) = planVideo(s, 1920, 1080, listOf(e))!!.bitrate
        assertEquals(10_000_000, rate(Settings(fps = 30)))
        assertEquals(15_000_000, rate(Settings(fps = 60)))
        assertEquals(5_000_000, rate(Settings(fps = 30, resolution = Resolution.P720)))
        assertEquals(6_500_000, rate(Settings(fps = 30), hevc))
        assertEquals(5_500_000, rate(Settings(fps = 30, codec = Codec.AV1), av1))
        assertEquals(5_000_000, rate(Settings(fps = 30, quality = Quality.SMALL)))
        assertEquals(20_000_000, rate(Settings(fps = 30, quality = Quality.BEST)))
    }

    @Test fun `bitrate manual vale e o limite do encoder tambem`() {
        val limited = caps(Codec.H264, maxBitrate = 12_000_000)
        assertEquals(40_000_000, plan(Settings(bitrateKbps = 40_000), encoders = arrayOf(h264)).bitrate)
        assertEquals(12_000_000, plan(Settings(bitrateKbps = 40_000), encoders = arrayOf(limited)).bitrate)
        assertEquals(12_000_000, plan(Settings(quality = Quality.BEST), encoders = arrayOf(limited)).bitrate)
    }

    @Test fun `estimativa por minuto`() {
        val p = plan(Settings(bitrateKbps = 8_000), encoders = arrayOf(h264))
        assertEquals(60, estimateMegabytesPerMinute(p, hasAudio = false))
        assertEquals(61, estimateMegabytesPerMinute(p, hasAudio = true))
        val huge = plan(Settings(bitrateKbps = 100_000), encoders = arrayOf(h264))
        assertEquals(750, estimateMegabytesPerMinute(huge, hasAudio = false))
    }
}
