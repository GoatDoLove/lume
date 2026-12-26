package lume.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

class AudioTimelineTest {
    private fun read(t: AudioTimeline, at: Long, frames: Int) =
        FloatArray(frames * 2).also { t.mixInto(it, at, frames, 1f) }

    private fun block(frames: Int, channels: Int = 2, value: (Int) -> Int) =
        ShortArray(frames * channels) { value(it / channels).toShort() }

    /** Contagem exata: cada quadro sai uma vez, na ordem, mesmo com o carimbo tremendo 10 ms. */
    @Test fun `sem deriva nada se perde nem se repete`() {
        val t = AudioTimeline(2)
        val random = Random(7)
        var pushed = 0L
        var pos = 0L
        repeat(30_000) {
            val n = 700 + random.nextInt(600)
            val first = pushed
            t.push(first + if (it == 0) 0 else random.nextLong(-480, 480), block(n) { i -> ((first + i) % 30_000).toInt() + 1 }, n)
            pushed += n
            while (pos + 1024 <= pushed - 9600) {
                val out = read(t, pos, 1024)
                for (i in 0 until 1024) assertEquals((pos + i) % 30_000 + 1f, out[2 * i], 0f)
                pos += 1024
            }
        }
        assertEquals(pushed, t.end)
        assertEquals(0, t.jumps)
    }

    /**
     * Fonte 200 ppm rápida e lenta por 2 h, com carimbo tremendo ±10 ms: um impulso a cada 5 s de tempo
     * real tem de sair no lugar. Erro máximo declarado: 4 ms.
     */
    @Test fun `duas horas de deriva ficam dentro de 4 ms`() {
        for (ppm in listOf(200, -200)) {
            val t = AudioTimeline(1)
            val random = Random(1)
            val speed = 1 + ppm / 1e6
            val data = ShortArray(960)
            var pos = 0L
            var worst = 0.0
            var found = 0
            val out = FloatArray(2048)
            val period = 5L * AUDIO_RATE
            for (b in 0 until 2 * 3600 * 50L) {
                val first = b * 960
                data.fill(0)
                // Impulso k: instante real k * period; na fonte, quadro k * period * speed.
                val k = Math.ceil(first / speed / period).toLong()
                val spike = (k * period * speed).roundToLong() - first
                if (spike in 0 until 960) data[spike.toInt()] = 20_000
                t.push((first / speed).roundToLong() + if (b == 0L) 0 else random.nextLong(-480, 481), data, 960)
                while (pos + 1024 <= first / speed - 9600) {
                    out.fill(0f)
                    if (t.mixInto(out, pos, 1024, 1f) > 5_000) {
                        val at = pos + (0 until 1024).maxBy { out[2 * it] }
                        worst = maxOf(worst, abs(at - (at.toDouble() / period).roundToLong() * period.toDouble()))
                        found++
                    }
                    pos += 1024
                }
            }
            println("deriva $ppm ppm: erro máximo ${worst / 48} ms, $found impulsos")
            assertTrue("$found impulsos", found >= 1438)
            assertTrue("erro de ${worst / 48} ms a $ppm ppm", worst <= 192)
            assertEquals(0, t.jumps)
        }
    }

    /** Uma emenda aparece como resíduo da recorrência do seno; a correção fica perto do arredondamento. */
    @Test fun `correcao de deriva nao estala`() {
        for (ppm in listOf(300, -300)) {
            val t = AudioTimeline(2)
            val speed = 1 + ppm / 1e6
            val w = 2 * PI * 1000 / AUDIO_RATE
            var pos = 0L
            var worst = 0.0
            var a = 0f
            var b = 0f
            for (n in 0 until 60 * 50L) {
                val first = n * 960
                t.push((first / speed).roundToLong(), block(960) { (20_000 * sin(w * (first + it))).roundToInt() }, 960)
                while (pos + 1024 <= first / speed - 9600) {
                    val out = read(t, pos, 1024)
                    for (i in 0 until 1024) {
                        val c = out[2 * i]
                        if (pos + i > 100) worst = maxOf(worst, abs(c - 2 * kotlin.math.cos(w) * b + a))
                        a = b
                        b = c
                    }
                    pos += 1024
                }
            }
            assertTrue("a correção não rodou", t.end != 60L * 50 * 960)
            println("resíduo a $ppm ppm: $worst de 20000")
            // Um quadro repetido no meio do seno daria mais de 2000.
            assertTrue("resíduo $worst", worst < 40)
        }
    }

    @Test fun `buraco vira silencio no lugar certo`() {
        val t = AudioTimeline(2)
        t.push(0, block(960) { 1000 }, 960)
        // Já consumido quando o som volta, 1 s depois.
        assertEquals(1000f, read(t, 0, 2000)[2 * 959], 0f)
        t.push(48_000, block(960) { 1000 }, 960)
        val out = read(t, 2000, 47_000)
        assertEquals(0f, out[2 * (47_999 - 2000)], 0f)
        assertEquals(1000f, out[2 * (48_000 + 200 - 2000)], 0f)
        assertEquals(1, t.jumps)
    }

    @Test fun `buraco curto e aberto onde comecou`() {
        val t = AudioTimeline(1)
        repeat(3) { t.push(it * 960L, block(960, 1) { 1000 }, 960) }
        // 60 ms perdidos: os blocos seguintes chegam com o instante certo.
        repeat(5) { t.push(3 * 960L + 2880 + it * 960L, block(960, 1) { 2000 }, 960) }
        assertEquals(1, t.jumps)
        val out = read(t, 0, 8 * 960 + 2880)
        assertEquals(1000f, out[2 * 2700], 0f)
        assertTrue((2880 until 5760).all { out[2 * it] == 0f })
        assertEquals(2000f, out[2 * 5900], 0f)
        assertEquals(8 * 960L + 2880, t.end)
        // Sem degrau de um quadro para o outro nas duas pontas.
        assertTrue((1 until 8 * 960).all { abs(out[2 * it] - out[2 * it - 2]) < 50 })
    }

    @Test fun `bloco repetido pelo sistema e retirado`() {
        val t = AudioTimeline(1)
        repeat(3) { t.push(it * 960L, block(960, 1) { 1000 }, 960) }
        repeat(6) { t.push(3 * 960L - 2400 + it * 960L, block(960, 1) { 1000 }, 960) }
        assertEquals(1, t.jumps)
        assertEquals(9 * 960L - 2400, t.end)
        assertTrue(read(t, 100, 6000).all { it == 1000f })
    }

    @Test fun `um carimbo errado isolado nao mexe no som`() {
        val t = AudioTimeline(1)
        for (b in 0 until 50L) t.push(b * 960 + if (b == 20L) 9000 else 0, block(960, 1) { 1000 }, 960)
        assertEquals(0, t.jumps)
        assertEquals(50 * 960L, t.end)
        assertTrue(read(t, 0, 48_000).all { it == 1000f })
    }

    @Test fun `bloco atrasado cai fora sem empurrar o seguinte`() {
        val t = AudioTimeline(1)
        t.push(0, block(480, 1) { 1000 }, 480)
        assertTrue(read(t, 4800, 4800).all { it == 0f })
        t.push(480, block(480, 1) { 2000 }, 480)
        t.push(960, block(8640 + 480, 1) { 3000 }, 9120)
        val out = read(t, 9600, 960)
        assertEquals(3000f, out[0], 0f)
        assertEquals(3000f, out[2 * 479], 0f)
        assertEquals(0f, out[2 * 480], 0f)
    }

    @Test fun `reabrir reposiciona pelo relogio`() {
        val t = AudioTimeline(2)
        t.push(0, block(4800) { 1000 }, 4800)
        read(t, 0, 1024)
        t.restart()
        t.push(6000, block(960) { 2000 }, 960)
        val out = read(t, 1024, 5976)
        assertEquals(1000f, out[2 * (4799 - 1024)], 0f)
        assertTrue((4800 until 6000).all { out[2 * (it - 1024)] == 0f })
        assertEquals(2000f, out[2 * (6500 - 1024)], 0f)
        t.restart()
        t.push(6500, block(960) { 3000 }, 960)
        assertEquals(7460L, t.end)
    }

    @Test fun `mixador parado nao estoura o anel`() {
        val t = AudioTimeline(1, 4096)
        for (b in 0 until 100L) t.push(b * 480, block(480, 1) { 1000 }, 480)
        val out = read(t, 0, 48_000)
        assertEquals(4096, (0 until 48_000).count { out[2 * it] == 1000f })
        assertEquals(1000f, out[2 * 47_999], 0f)
    }

    @Test fun `mono vai aos dois lados`() {
        val t = AudioTimeline(1)
        t.push(0, shortArrayOf(100, -200), 2)
        assertArrayEquals(floatArrayOf(100f, 100f, -200f, -200f), read(t, 0, 2), 0f)
    }

    private fun Double.roundToLong() = Math.round(this)
}
