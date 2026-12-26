package lume.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

class AudioMixerTest {
    private fun source(channels: Int, frames: Int, value: (Int) -> Int) = AudioTimeline(channels).also {
        it.push(0, ShortArray(frames * channels) { i -> value(i / channels).toShort() }, frames)
    }

    private fun mix(mixer: AudioMixer, blocks: Int): ShortArray {
        val all = ShortArray(blocks * AAC_FRAMES * 2)
        val out = ShortArray(AAC_FRAMES * 2)
        repeat(blocks) {
            assertEquals(it.toLong() * AAC_FRAMES, mixer.position)
            mixer.take(out)
            out.copyInto(all, it * out.size)
        }
        return all
    }

    @Test fun `som que cabe sai identico`() {
        val random = Random(3)
        val pcm = ShortArray(AAC_FRAMES * 8 * 2) { random.nextInt(-32768, 32768).toShort() }
        val game = AudioTimeline(2).also { it.push(0, pcm, AAC_FRAMES * 8) }
        assertArrayEquals(pcm, mix(AudioMixer(game, null, 100, 0), 8))
    }

    @Test fun `volume do microfone vai de zero a 200`() {
        for ((volume, expected) in listOf(0 to 1000, 50 to 1500, 100 to 2000, 200 to 3000, 900 to 3000)) {
            val mixer = AudioMixer(source(2, 4096) { 1000 }, source(1, 4096) { 1000 }, volume, 0)
            assertEquals(expected, mix(mixer, 2)[1000].toInt())
        }
    }

    /** Jogo no máximo e microfone a 200% no máximo: nada passa do limite nem dá a volta, e a onda não achata. */
    @Test fun `saturacao baixa o volume sem deformar`() {
        val n = AAC_FRAMES * 24
        fun wave(i: Int) = (32_000 * sin(2 * PI * 440 * i / AUDIO_RATE)).toInt()
        val loud = AAC_FRAMES * 8 + 300 until AAC_FRAMES * 12
        val mixer = AudioMixer(source(2, n, ::wave), source(1, n) { if (it in loud) wave(it) else 0 }, 200, 0)
        val out = mix(mixer, 23)
        var worstStep = 0
        for (f in 1 until out.size / 2) {
            val clean = wave(f) * if (f in loud) 3 else 1
            assertTrue(abs(out[2 * f].toInt()) <= 32767)
            assertTrue("sinal trocado em $f", out[2 * f] * clean.toLong() >= 0)
            if (f - 1 in loud == f in loud) worstStep = maxOf(worstStep, abs(out[2 * f] - out[2 * f - 2]))
        }
        // O maior passo de um seno de 440 Hz neste nível é 1845; achatar ou estalar passaria disso.
        assertTrue("passo $worstStep", worstStep < 2000)
        // Antes do trecho alto e bem depois dele o som volta a ser exato.
        assertEquals(wave(5000), out[2 * 5000].toInt())
        val late = AAC_FRAMES * 22 + 77
        assertEquals(wave(late), out[2 * late].toInt())
        // No trecho alto o pico encosta no topo.
        assertTrue((AAC_FRAMES * 10 until AAC_FRAMES * 11).maxOf { out[2 * it].toInt() } > 32_000)
    }

    @Test fun `sem fontes sai silencio`() {
        assertTrue(mix(AudioMixer(null, null, 100, 0), 3).all { it == 0.toShort() })
    }

    @Test fun `silencio liga aos 20 s e so desliga com som sustentado`() {
        val s = AudioSilence()
        repeat(19) { assertFalse(s.update(0, AUDIO_RATE)) }
        assertFalse(s.update(500, 1024))
        repeat(19) { assertFalse(s.update(5, AUDIO_RATE)) }
        assertTrue(s.update(0, AUDIO_RATE))
        // Ruído baixo e estalo isolado não apagam o aviso.
        repeat(100) { assertTrue(s.update(20, 1024)) }
        assertTrue(s.update(9000, 1024))
        assertTrue(s.update(0, 1024))
        repeat(2) { assertTrue(s.update(9000, 1024)) }
        assertFalse(s.update(9000, 1024))
        // Baixinho, mas não silêncio.
        repeat(60) { assertFalse(s.update(20, AUDIO_RATE)) }
    }
}
