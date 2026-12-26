package lume.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioClockTest {
    private val ms = 1_000_000L

    @Test fun `regua nao acumula arredondamento`() {
        val r = AudioRuler(5_000_000_123L)
        assertEquals(5_000_000L, r.ptsUs(0))
        assertEquals(5_000_000L + 36_000_000_000L, r.ptsUs(36_000L * AUDIO_RATE))
        assertEquals(4_957_333L, r.ptsUs(-2048))
        var last = Long.MIN_VALUE
        for (k in 0 until 1_000_000L) {
            val pts = r.ptsUs(k * AAC_FRAMES)
            assertTrue(pts > last && pts == 5_000_000L + k * AAC_FRAMES * 1_000_000 / AUDIO_RATE)
            last = pts
        }
        assertEquals(48L, r.frameAt(5_000_000_123L + ms))
        assertEquals(-48L, r.frameAt(5_000_000_123L - ms))
    }

    @Test fun `usa o carimbo do sistema`() {
        val c = AudioClock()
        // 1440 quadros captados aos 100 ms; o bloco de 960 começou no quadro 480.
        assertEquals(80 * ms, c.blockStart(480, 960, 112 * ms, true, 1440, 100 * ms))
    }

    @Test fun `carimbo que falha uma vez segue do ultimo bom`() {
        val c = AudioClock()
        c.blockStart(0, 960, 30 * ms, true, 960, 25 * ms)
        assertEquals(25 * ms, c.blockStart(960, 960, 49 * ms, false, 0, 0))
        assertEquals(45 * ms, c.blockStart(1920, 960, 70 * ms, true, 9_999_999, 70 * ms))
        assertFalse(c.fallback)
    }

    @Test fun `carimbo mentiroso perde a confianca`() {
        for (lie in listOf(0L, 400 * ms, 1_700_000_000_000L * ms)) {
            val c = AudioClock()
            for (b in 1..6L) {
                val now = (1000 + b * 20) * ms
                assertEquals(now - 20 * ms, c.blockStart((b - 1) * 960, 960, now, true, b * 960, lie))
            }
            assertTrue(c.fallback)
            // Só uma nova abertura dá outra chance.
            assertEquals(1180 * ms, c.blockStart(9600, 960, 1200 * ms, true, 10560, 1200 * ms - 1))
            c.reset()
            assertEquals(1195 * ms, c.blockStart(0, 960, 1220 * ms, true, 960, 1215 * ms))
        }
    }
}
