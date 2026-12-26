package lume.core

/** Lista de inteiros em páginas: crescer não copia o que já existe nem pede um bloco enorme no meio do jogo. */
internal class Mp4Ints {
    private val pages = ArrayList<IntArray>()
    var size = 0
        private set

    fun add(v: Int) {
        if (size shr PAGE_BITS == pages.size) pages += IntArray(1 shl PAGE_BITS)
        size++
        set(size - 1, v)
    }

    operator fun get(i: Int) = pages[i shr PAGE_BITS][i and PAGE_MASK]

    operator fun set(i: Int, v: Int) {
        pages[i shr PAGE_BITS][i and PAGE_MASK] = v
    }

    fun truncate(n: Int) {
        size = n
    }

    private companion object {
        const val PAGE_BITS = 13
        const val PAGE_MASK = (1 shl PAGE_BITS) - 1
    }
}

/** Uma faixa e o índice de tudo que já entrou nela. Tempos em unidades de [scale] por segundo. */
internal class Mp4Track(
    val video: Boolean,
    val width: Int,
    val height: Int,
    val scale: Int,
    /** Duração da última amostra enquanto a seguinte não chega. */
    val sampleDuration: Int,
    /** A caixa inteira de `stsd` (avc1, hvc1, av01 ou mp4a). */
    val entry: ByteArray,
) {
    val id get() = if (video) VIDEO_ID else AUDIO_ID

    private val sizes = Mp4Ints()
    private val durations = Mp4Ints()
    val chunkAt = ArrayList<Long>()
    val chunkCount = Mp4Ints()

    var first = 0L
        private set
    var last = 0L
        private set

    /** Amostras que já estão em um fragmento completo no disco, e o tempo da última. */
    var written = 0
        private set
    private var writtenLast = 0L

    val count get() = sizes.size
    val end get() = if (count == 0) 0 else last + durations[count - 1]

    fun size(i: Int) = sizes[i] and Int.MAX_VALUE
    fun key(i: Int) = sizes[i] < 0
    fun duration(i: Int) = durations[i]

    /** [at] precisa ser maior que o tempo da amostra anterior: é ele que define a duração dela. */
    fun add(at: Long, size: Int, key: Boolean, duration: Int = sampleDuration) {
        if (count == 0) first = at else endAt(at)
        last = at
        sizes.add(if (key) size or Int.MIN_VALUE else size)
        durations.add(duration)
    }

    /** Estica ou encurta a última amostra para acabar em [at]. */
    fun endAt(at: Long) {
        durations[count - 1] = (at - last).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    }

    fun commit(chunk: Long) {
        chunkAt += chunk
        chunkCount.add(count - written)
        written = count
        writtenLast = last
    }

    fun rollback() {
        sizes.truncate(written)
        durations.truncate(written)
        last = writtenLast
    }

    companion object {
        const val VIDEO_ID = 1
        const val AUDIO_ID = 2
        const val VIDEO_SCALE = 90_000

        /** Quadros de áudio por amostra AAC-LC. */
        const val AAC_FRAME = 1024

        /** `null` se [format] não traz os parâmetros do codec. */
        fun of(format: TrackFormat.Video): Mp4Track? {
            val config = decoderConfig(format.codec, format.config) ?: return null
            val (kind, configKind) = when (format.codec) {
                Codec.H264 -> "avc1" to "avcC"
                Codec.HEVC -> "hvc1" to "hvcC"
                Codec.AV1 -> "av01" to "av1C"
            }
            val entry = Mp4Boxes.bytes {
                box(kind) {
                    zeros(6)
                    u16(1)
                    zeros(16)
                    u16(format.width)
                    u16(format.height)
                    u32(0x48_0000)
                    u32(0x48_0000)
                    u32(0)
                    u16(1)
                    zeros(32)
                    u16(24)
                    u16(0xffff)
                    box(configKind) { bytes(config) }
                    box("colr") {
                        text("nclx")
                        u16(format.color.primaries)
                        u16(format.color.transfer)
                        u16(format.color.matrix)
                        u8(if (format.color.fullRange) 0x80 else 0)
                    }
                }
            }
            return Mp4Track(true, format.width, format.height, VIDEO_SCALE, VIDEO_SCALE / format.fps.coerceAtLeast(1), entry)
        }

        fun of(format: TrackFormat.Audio): Mp4Track {
            val asc = format.config
            val entry = Mp4Boxes.bytes {
                box("mp4a") {
                    zeros(6)
                    u16(1)
                    zeros(8)
                    u16(format.channels)
                    u16(16)
                    u32(0)
                    u32(format.sampleRate.toLong() shl 16)
                    full("esds", 0, 0) {
                        u8(3)
                        u8(23 + asc.size)
                        zeros(3)
                        u8(4)
                        u8(15 + asc.size)
                        u8(0x40)
                        u8(0x15)
                        zeros(3)
                        u32(format.bitrate)
                        u32(format.bitrate)
                        u8(5)
                        u8(asc.size)
                        bytes(asc)
                        u8(6)
                        u8(1)
                        u8(2)
                    }
                }
            }
            return Mp4Track(false, 0, 0, format.sampleRate, AAC_FRAME, entry)
        }
    }
}

private const val MOVIE_SCALE = 1000

/** De 1904, onde o MP4 começa a contar, até 1970. */
internal const val MP4_EPOCH = 2_082_844_800L

private fun Mp4Boxes.matrix() {
    for (i in 0 until 9) u32(if (i == 8) 0x4000_0000 else if (i % 4 == 0) 0x1_0000 else 0)
}

/** [init]: índice vazio do começo, seguido de fragmentos. Senão, o índice completo. */
internal fun Mp4Boxes.moov(tracks: List<Mp4Track>, createdAtMs: Long, init: Boolean) {
    fun movie(t: Mp4Track, v: Long) = v * MOVIE_SCALE / t.scale
    fun endOf(t: Mp4Track) = if (init) 0 else t.end
    val created = createdAtMs / 1000 + MP4_EPOCH
    box("moov") {
        full("mvhd", 1, 0) {
            u64(created)
            u64(created)
            u32(MOVIE_SCALE)
            u64(tracks.maxOf { movie(it, endOf(it)) })
            u32(0x1_0000)
            u16(0x100)
            zeros(10)
            matrix()
            zeros(24)
            u32(Mp4Track.AUDIO_ID + 1)
        }
        for (t in tracks) {
            box("trak") {
                full("tkhd", 1, 3) {
                    u64(created)
                    u64(created)
                    u32(t.id)
                    u32(0)
                    u64(movie(t, endOf(t)))
                    zeros(10)
                    u16(if (t.video) 0 else 1)
                    u16(if (t.video) 0 else 0x100)
                    u16(0)
                    matrix()
                    u32(t.width shl 16)
                    u32(t.height shl 16)
                }
                if (!init && t.first > 0) {
                    // Faixa que começa depois do vídeo: espaço vazio, depois a mídia inteira.
                    box("edts") {
                        full("elst", 1, 0) {
                            u32(2)
                            u64(movie(t, t.first))
                            u64(-1)
                            u32(0x1_0000)
                            u64(movie(t, t.end - t.first))
                            u64(0)
                            u32(0x1_0000)
                        }
                    }
                }
                box("mdia") {
                    full("mdhd", 1, 0) {
                        u64(created)
                        u64(created)
                        u32(t.scale)
                        u64(if (init) 0 else t.end - t.first)
                        u16(0x55c4) // "und"
                        u16(0)
                    }
                    full("hdlr", 0, 0) {
                        u32(0)
                        text(if (t.video) "vide" else "soun")
                        zeros(12)
                        text(if (t.video) "Video" else "Audio")
                        u8(0)
                    }
                    box("minf") {
                        if (t.video) full("vmhd", 0, 1) { zeros(8) } else full("smhd", 0, 0) { u32(0) }
                        box("dinf") {
                            full("dref", 0, 0) {
                                u32(1)
                                full("url ", 0, 1) {}
                            }
                        }
                        box("stbl") { sampleTable(t, init) }
                    }
                }
            }
        }
        if (init) {
            box("mvex") {
                for (t in tracks) {
                    full("trex", 0, 0) {
                        u32(t.id)
                        u32(1)
                        zeros(12)
                    }
                }
            }
        }
    }
}

private fun Mp4Boxes.sampleTable(t: Mp4Track, init: Boolean) {
    val samples = if (init) 0 else t.count
    val chunks = if (init) 0 else t.chunkAt.size
    full("stsd", 0, 0) {
        u32(1)
        bytes(t.entry)
    }
    full("stts", 0, 0) {
        u32(runs(samples, t::duration) { _, _, _ -> })
        runs(samples, t::duration) { _, n, v -> u32(n); u32(v) }
    }
    if (t.video && !init) {
        full("stss", 0, 0) {
            var keys = 0
            for (i in 0 until samples) if (t.key(i)) keys++
            u32(keys)
            for (i in 0 until samples) if (t.key(i)) u32(i + 1)
        }
    }
    full("stsc", 0, 0) {
        u32(runs(chunks, t.chunkCount::get) { _, _, _ -> })
        runs(chunks, t.chunkCount::get) { first, _, v -> u32(first + 1); u32(v); u32(1) }
    }
    full("stsz", 0, 0) {
        u32(0)
        u32(samples)
        for (i in 0 until samples) u32(t.size(i))
    }
    full("co64", 0, 0) {
        u32(chunks)
        for (i in 0 until chunks) u64(t.chunkAt[i])
    }
}

/** Agrupa valores iguais seguidos; devolve quantos grupos. */
private inline fun runs(n: Int, value: (Int) -> Int, each: (first: Int, count: Int, value: Int) -> Unit): Int {
    var groups = 0
    var first = 0
    while (first < n) {
        val v = value(first)
        var next = first + 1
        while (next < n && value(next) == v) next++
        each(first, next - first, v)
        first = next
        groups++
    }
    return groups
}
