package lume.core

import java.nio.ByteBuffer

/*
 * Do que o encoder entrega (Annex B, OBUs) para o que o MP4 guarda: NALs com prefixo de tamanho, sem
 * parâmetros nem delimitadores, que vão no cabeçalho do arquivo.
 */

private const val LOW_BITS = 0x0101010101010101L
private const val HIGH_BITS = 0x7f7f7f7f7f7f7f7fL.inv()

/** Chama [each] com início e fim de cada NAL entre `position` e `limit`, sem código de início nem zeros do fim. */
internal inline fun annexB(data: ByteBuffer, each: (start: Int, end: Int) -> Unit) {
    val limit = data.limit()
    var i = data.position()
    var start = -1
    while (true) {
        val last = i + 3 > limit
        if (!last) {
            if (i + 8 <= limit) {
                // Oito bytes sem nenhum zero não começam código de início: pula todos de uma vez.
                val word = data.getLong(i)
                if ((word - LOW_BITS) and word.inv() and HIGH_BITS == 0L) {
                    i += 8
                    continue
                }
            }
            if (data.get(i).toInt() != 0 || data.get(i + 1).toInt() != 0 || data.get(i + 2).toInt() != 1) {
                i++
                continue
            }
        }
        if (start >= 0) {
            // Zeros no fim pertencem ao próximo código de início (00 00 00 01), nunca ao NAL.
            var end = if (last) limit else i
            while (end > start && data.get(end - 1).toInt() == 0) end--
            if (end > start) each(start, end)
        }
        if (last) break
        i += 3
        start = i
    }
}

/** Chama [each] com tipo, início, início do conteúdo e fim de cada OBU. Para no primeiro pedaço inválido. */
internal inline fun obus(data: ByteBuffer, each: (type: Int, start: Int, payload: Int, end: Int) -> Unit) {
    val limit = data.limit()
    var start = data.position()
    while (start < limit) {
        val header = data.get(start).toInt()
        var payload = start + 1 + (header shr 2 and 1)
        var size = (limit - payload).toLong()
        if (header and 2 != 0) {
            size = 0
            var shift = 0
            while (true) {
                if (payload >= limit || shift > 28) {
                    size = Long.MAX_VALUE / 2
                    break
                }
                val b = data.get(payload++).toInt()
                size = size or ((b and 0x7f).toLong() shl shift)
                shift += 7
                if (b and 0x80 == 0) break
            }
        }
        val end = payload + size
        if (size < 0 || end > limit) break
        each(header shr 3 and 15, start, payload, end.toInt())
        start = end.toInt()
    }
}

/** Os pedaços de uma amostra que vão para o arquivo. Um objeto por thread, reaproveitado: nada aloca por amostra. */
internal class BitstreamPieces {
    private var starts = IntArray(64)
    private var ends = IntArray(64)
    private var count = 0
    private var prefixed = false

    /** Bytes que [copy] vai escrever; 0 se não há nada a guardar. */
    var size = 0
        private set

    /** [codec] `null`: a amostra inteira, como está (AAC). */
    fun scan(codec: Codec?, data: ByteBuffer) {
        count = 0
        size = 0
        prefixed = codec == Codec.H264 || codec == Codec.HEVC
        when (codec) {
            null -> if (data.hasRemaining()) add(data.position(), data.limit())
            // O delimitador temporal (2) é proibido em MP4.
            Codec.AV1 -> obus(data) { type, start, _, end -> if (type != 2) add(start, end) }
            else -> annexB(data) { start, end -> if (!isHeader(codec, nalType(codec, data.get(start)))) add(start, end) }
        }
    }

    private fun add(start: Int, end: Int) {
        size += end - start
        if (prefixed) {
            size += 4
        } else if (count > 0 && ends[count - 1] == start) {
            ends[count - 1] = end
            return
        }
        if (count == starts.size) {
            starts = starts.copyOf(count * 2)
            ends = ends.copyOf(count * 2)
        }
        starts[count] = start
        ends[count++] = end
    }

    fun copy(data: ByteBuffer, into: ByteBuffer, at: Int) {
        val position = data.position()
        val limit = data.limit()
        into.clear()
        into.position(at)
        for (i in 0 until count) {
            if (prefixed) into.putInt(ends[i] - starts[i])
            data.limit(ends[i])
            data.position(starts[i])
            into.put(data)
            data.limit(limit)
        }
        data.position(position)
    }
}

private fun nalType(codec: Codec, first: Byte) =
    if (codec == Codec.HEVC) first.toInt() shr 1 and 0x3f else first.toInt() and 0x1f

private fun isHeader(codec: Codec, type: Int) = if (codec == Codec.HEVC) type in 32..35 else type in 7..9

/** O conteúdo de avcC, hvcC ou av1C. `null` se faltam parâmetros. */
internal fun decoderConfig(codec: Codec, config: ByteArray): ByteArray? = when (codec) {
    Codec.H264 -> avcC(config)
    Codec.HEVC -> hvcC(config)
    Codec.AV1 -> av1C(config)
}

private fun parameterSets(codec: Codec, config: ByteArray, type: Int): List<ByteArray> {
    val found = ArrayList<ByteArray>()
    annexB(ByteBuffer.wrap(config)) { start, end ->
        if (nalType(codec, config[start]) == type) {
            val nal = config.copyOfRange(start, end)
            if (found.none { it.contentEquals(nal) }) found += nal
        }
    }
    return found
}

private fun avcC(config: ByteArray): ByteArray? {
    val sps = parameterSets(Codec.H264, config, 7)
    val pps = parameterSets(Codec.H264, config, 8)
    val first = sps.firstOrNull() ?: return null
    if (first.size < 4 || pps.isEmpty()) return null
    return Mp4Boxes.bytes {
        u8(1)
        bytes(first, 1, 3)
        u8(0xff)
        u8(0xe0 or sps.size)
        sps.forEach { u16(it.size); bytes(it) }
        u8(pps.size)
        pps.forEach { u16(it.size); bytes(it) }
        // High: croma 4:2:0, 8 bits, sem extensão. O gravador só pede perfis de 8 bits.
        if (first[1].toInt() and 0xff in intArrayOf(100, 110, 122, 144)) u32(0xfdf8f800)
    }
}

private fun hvcC(config: ByteArray): ByteArray? {
    val sets = intArrayOf(32, 33, 34).map { it to parameterSets(Codec.HEVC, config, it) }
    if (sets.any { it.second.isEmpty() }) return null
    // Cabeçalho do NAL (2) + 1 byte de vps_id e subcamadas, depois 12 bytes de perfil, tier e nível.
    val sps = unescape(sets[1].second[0])
    if (sps.size < 15) return null
    return Mp4Boxes.bytes {
        u8(1)
        bytes(sps, 3, 12)
        u32(0xf000fcfd)
        u32(0xf8f80000)
        // 1 subcamada temporal, aninhada, tamanhos de 4 bytes.
        u8(0b0000_1111)
        u8(sets.size)
        for ((type, nals) in sets) {
            u8(0x80 or type)
            u16(nals.size)
            nals.forEach { u16(it.size); bytes(it) }
        }
    }
}

/** Remove os bytes de prevenção de emulação (00 00 03 -> 00 00). */
private fun unescape(nal: ByteArray): ByteArray {
    val out = ByteArray(nal.size)
    var n = 0
    var zeros = 0
    for (b in nal) {
        if (zeros >= 2 && b.toInt() == 3) {
            zeros = 0
            continue
        }
        zeros = if (b.toInt() == 0) zeros + 1 else 0
        out[n++] = b
    }
    return out.copyOf(n)
}

private class Bits(private val data: ByteArray, private var bit: Int, private val end: Int) {
    fun get(n: Int): Int {
        var v = 0
        repeat(n) {
            if (bit >= end) return -1
            v = v shl 1 or (data[bit shr 3].toInt() shr (7 - (bit and 7)) and 1)
            bit++
        }
        return v
    }
}

/** Aceita também o cabeçalho de sequência solto: há encoders que o entregam no lugar do av1C. */
private fun av1C(config: ByteArray): ByteArray? {
    if (config.size >= 4 && config[0] == 0x81.toByte()) return config
    obus(ByteBuffer.wrap(config)) { type, start, payload, end ->
        if (type == 1) return av1C(config, start, payload, end)
    }
    return null
}

private fun av1C(data: ByteArray, start: Int, payload: Int, end: Int): ByteArray? {
    val b = Bits(data, payload * 8, end * 8)
    val profile = b.get(3)
    b.get(1)
    val level: Int
    var tier = 0
    if (b.get(1) == 1) {
        level = b.get(5)
    } else {
        if (b.get(1) == 1) {
            // timing_info: duas palavras de 32 bits, depois equal_picture_interval.
            b.get(32)
            b.get(32)
            if (b.get(1) == 1) {
                var zeros = 0
                while (b.get(1) == 0) zeros++
                b.get(zeros)
            }
            if (b.get(1) == 1) b.get(5 + 32 + 5 + 5)
        }
        b.get(1 + 5 + 12)
        level = b.get(5)
        if (level > 7) tier = b.get(1)
    }
    if (profile < 0 || level < 0 || tier < 0) return null
    return Mp4Boxes.bytes {
        u8(0x81)
        u8(profile shl 5 or level)
        // 8 bits, 4:2:0.
        u8(tier shl 7 or 0b1100)
        u8(0)
        bytes(data, start, end - start)
    }
}
