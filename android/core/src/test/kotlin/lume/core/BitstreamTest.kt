package lume.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.random.Random

class BitstreamTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun nals(d: ByteArray): List<List<Byte>> {
        val out = ArrayList<List<Byte>>()
        annexB(ByteBuffer.wrap(d)) { s, e -> out += d.slice(s until e) }
        return out
    }

    private fun sample(codec: Codec, d: ByteArray): ByteArray {
        val p = BitstreamPieces()
        p.scan(codec, ByteBuffer.wrap(d))
        return ByteBuffer.allocate(p.size).also { p.copy(ByteBuffer.wrap(d), it, 0) }.array()
    }

    @Test fun `separa codigos de inicio misturados e tira o enchimento`() {
        val d = bytes(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 9, 0, 0, 0, 0, 1, 0x65, 0, 0, 3, 7)
        assertEquals(listOf(bytes(0x67, 1, 2), bytes(0x68, 9), bytes(0x65, 0, 0, 3, 7)).map { it.toList() }, nals(d))
        assertEquals(0, nals(bytes()).size + nals(bytes(0, 0, 1)).size)
    }

    @Test fun `a busca rapida acha o mesmo que a ingenua`() {
        val random = Random(5)
        repeat(3000) {
            // Muitos zeros e uns, para os códigos caírem em qualquer alinhamento.
            val d = ByteArray(random.nextInt(80)) { if (random.nextInt(3) == 0) random.nextInt(1, 256).toByte() else random.nextInt(2).toByte() }
            val starts = (0..d.size - 3).filter { d[it] == 0.toByte() && d[it + 1] == 0.toByte() && d[it + 2] == 1.toByte() }
            val expected = starts.mapIndexed { i, s ->
                d.slice(s + 3 until (starts.getOrNull(i + 1) ?: d.size)).dropLastWhile { it == 0.toByte() }
            }.filter { it.isNotEmpty() }
            assertEquals(expected, nals(d))
        }
    }

    @Test fun `parametros saem da amostra e vao para a configuracao`() {
        val d = bytes(0, 0, 1, 0x67, 1, 2, 3, 0, 0, 1, 0x68, 9, 0, 0, 1, 0x65, 5)
        assertArrayEquals(bytes(0, 0, 0, 2, 0x65, 5), sample(Codec.H264, d))
        assertNotNull(decoderConfig(Codec.H264, d))
        assertNull(decoderConfig(Codec.H264, bytes(0, 0, 1, 0x65, 5)))
        // AV1: o delimitador temporal sai, o resto fica como está.
        assertArrayEquals(bytes(0x32, 1, 7), sample(Codec.AV1, bytes(0x12, 0, 0x32, 1, 7)))
    }

    @Test fun `entrada quebrada nunca derruba`() {
        val random = Random(9)
        repeat(2000) {
            val d = random.nextBytes(random.nextInt(64))
            for (c in Codec.entries) {
                sample(c, d)
                decoderConfig(c, d)
            }
        }
    }
}
