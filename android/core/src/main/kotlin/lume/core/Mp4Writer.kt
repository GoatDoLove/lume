package lume.core

import java.nio.ByteBuffer

/**
 * Escritor de MP4 "híbrido".
 *
 * Durante a gravação o arquivo é um MP4 fragmentado: se o app morrer, tudo até o último fragmento continua
 * legível. Ao parar, o índice completo vai para o fim e os 16 bytes reservados no começo viram um
 * cabeçalho `mdat` que engloba os fragmentos. O resultado é um MP4 comum, sem copiar um byte de mídia.
 *
 * O conserto de um arquivo interrompido ([Mp4Recovery]) refaz o índice a partir dos fragmentos e termina
 * por este mesmo [finish].
 */
internal class Mp4Writer(
    private val file: MediaFile,
    private val scratch: ByteBuffer,
    val tracks: MutableList<Mp4Track>,
    private val createdAtMs: Long,
    /** Onde acaba o último fragmento bom. */
    var end: Long,
) {
    private var fragments = 0

    /** Acrescenta ao arquivo o índice vazio com as faixas atuais. De novo se o som só aparecer depois. */
    fun writeInit() {
        end += Mp4Boxes.write(file, end, scratch) {
            if (end == 0L) {
                bytes(HEAD)
                box("free") { zeros(8) } // vira o cabeçalho do mdat em finish()
            }
            moov(tracks, createdAtMs, true)
        }
    }

    /**
     * Grava em um fragmento as amostras acrescentadas às faixas desde o anterior. [data] tem os bytes delas:
     * todo o vídeo, depois todo o som. A última amostra vai com duração provisória; quem a corrige é o
     * tempo inicial do fragmento seguinte.
     */
    fun flush(data: List<ByteBuffer>) {
        if (tracks.all { it.written == it.count }) return
        fun payloadOf(t: Mp4Track): Long {
            var n = 0L
            for (i in t.written until t.count) n += t.size(i)
            return n
        }
        val payload = data.sumOf { it.remaining().toLong() }
        check(payload == tracks.sumOf(::payloadOf)) { "fragmento com $payload bytes" }
        val head = Mp4Boxes.write(file, end, scratch) {
            var at = total // a mídia vem logo depois do que este bloco escreve
            box("moof") {
                full("mfhd", 0, 0) { u32(fragments + 1) }
                for (t in tracks) {
                    if (t.written == t.count) continue
                    box("traf") {
                        full("tfhd", 0, 0x02_0000) { u32(t.id) } // default-base-is-moof
                        full("tfdt", 1, 0) { u64(time(t, t.written)) }
                        // Posição dos dados; duração, tamanho e tipo por amostra.
                        full("trun", 0, 0x701) {
                            u32(t.count - t.written)
                            u32(at)
                            for (i in t.written until t.count) {
                                u32(t.duration(i))
                                u32(t.size(i))
                                u32(if (t.key(i)) SYNC_FLAGS else OTHER_FLAGS)
                            }
                        }
                    }
                    at += payloadOf(t)
                }
            }
            u32(payload + 8)
            text("mdat")
        }
        var at = end + head
        for (b in data) {
            val n = b.remaining()
            file.write(at, b)
            at += n
        }
        // Só agora o fragmento existe. Se algo acima falhou, rollback() volta para `end`.
        var chunk = end + head
        for (t in tracks) {
            if (t.written == t.count) continue
            val n = payloadOf(t)
            t.commit(chunk)
            chunk += n
        }
        end = at
        fragments++
    }

    private fun time(t: Mp4Track, sample: Int): Long {
        var at = t.last
        for (i in sample until t.count - 1) at -= t.duration(i)
        return at
    }

    /** Desfaz um fragmento que não terminou de ser escrito. */
    fun rollback() {
        tracks.forEach(Mp4Track::rollback)
        file.truncate(end)
    }

    /** Fecha como MP4 comum e leva ao armazenamento. Pode ser repetido se falhar. */
    fun finish() {
        val used = tracks.filter { it.count > 0 }
        Mp4Boxes.write(file, end, scratch) { moov(used, createdAtMs, false) }
        // Só com o índice no arquivo os 16 bytes mudam: uma queda no meio não perde nada, porque o conserto
        // não depende do que há neles.
        scratch.clear()
        scratch.putInt(1).put(MDAT).putLong(end - HEAD.size)
        scratch.flip()
        file.write(HEAD.size.toLong(), scratch)
        file.sync()
    }

    companion object {
        const val SYNC_FLAGS = 0x0200_0000
        const val OTHER_FLAGS = 0x0101_0000
        const val RESERVED = 16
        private val MDAT = "mdat".toByteArray(Charsets.US_ASCII)

        // A "versão menor" é livre e os reprodutores a ignoram: reconhece os nossos arquivos.
        val HEAD: ByteArray = Mp4Boxes.bytes { box("ftyp") { text("isomLumeisomiso6mp41") } }
    }
}
