package lume.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.random.Random

class RingTrackTest {
    private fun RingTrack.push(data: ByteArray, time: Long, key: Boolean, pin: Long = Long.MAX_VALUE): Boolean {
        val at = reserve(data.size, pin)
        if (at < 0) return false
        memory.clear()
        memory.position(at)
        memory.put(data)
        commit(at, data.size, time, key, 0)
        return true
    }

    private fun RingTrack.bytes(i: Long) = ByteArray(size(i)) { memory.get(offset(i) + it) }

    @Test fun `nunca estraga uma amostra guardada nem segurada`() {
        val random = Random(11)
        repeat(20) {
            val ring = RingTrack(ByteBuffer.allocateDirect(1000), 64)
            val all = ArrayList<ByteArray>()
            var pin = 0L
            repeat(3000) { n ->
                val data = random.nextBytes(random.nextInt(1, if (n % 100 < 50) 300 else 12))
                if (ring.push(data, n * 10L, random.nextInt(8) == 0, pin)) all += data
                if (random.nextInt(3) == 0) pin = random.nextLong(pin, ring.head + 1)
                if (random.nextInt(5) == 0) ring.trim(pin, 200, 900)
                assertTrue(ring.tail <= pin && ring.head == all.size.toLong())
                for (i in ring.tail until ring.head) assertArrayEquals(all[i.toInt()], ring.bytes(i))
                assertEquals((pin until ring.head).sumOf { all[it.toInt()].size.toLong() }, ring.bytesSince(pin))
                val keys = (ring.tail until ring.head).filter(ring::key)
                assertEquals(keys.firstOrNull() ?: -1L, ring.firstKey())
            }
        }
    }

    @Test fun `guarda o tempo pedido e corta em quadro-chave`() {
        val ring = RingTrack(ByteBuffer.allocate(1 shl 20), 1024)
        for (ms in 0L until 60_000 step 100) {
            ring.push(ByteArray(10), ms * 1000, ms % 2000 == 0L)
            ring.trim(Long.MAX_VALUE, 5_000_000, 1 shl 20)
        }
        assertTrue(ring.key(ring.tail))
        assertTrue(ring.newest - ring.time(ring.tail) in 5_000_000..7_000_000)
        assertEquals(56_000_000, ring.time(ring.keyAt(57_000_000)))
        assertEquals(ring.tail, ring.keyAt(0))
        assertEquals(57_000_000, ring.time(ring.since(56_950_000)))
    }

    @Test fun `teto de bytes vence o tempo`() {
        val ring = RingTrack(ByteBuffer.allocate(2000), 1024)
        for (i in 0L until 600) {
            ring.push(ByteArray(50), i * 100_000, i % 10 == 0L)
            ring.trim(Long.MAX_VALUE, 600_000_000, 1500)
            assertTrue(ring.bytesSince(ring.tail) <= 1500 + 500)
        }
        assertTrue(ring.head - ring.tail >= 10)
    }

    @Test fun `amostra maior que o anel e recusada`() {
        val ring = RingTrack(ByteBuffer.allocate(100), 16)
        assertEquals(-1, ring.reserve(101, Long.MAX_VALUE))
        assertEquals(0, ring.reserve(100, Long.MAX_VALUE))
    }
}
