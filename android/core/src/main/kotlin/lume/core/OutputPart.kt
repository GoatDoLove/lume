package lume.core

import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Um arquivo em escrita: leva o relógio da sessão para o tempo do arquivo, sem as pausas. Vídeo e som usam
 * os mesmos trechos, então não há como um andar sem o outro. Só a thread de escrita usa.
 */
internal class OutputPart(
    private val file: PendingVideo,
    scratch: ByteBuffer,
    /** Índice do formato de vídeo em [RingOutput]; outro formato pede outro arquivo. */
    val format: Int,
    private val video: Mp4Track,
    createdAtMs: Long,
) {
    /** Trecho contínuo da sessão. [at]: onde começa no arquivo. */
    private class Segment(val from: Long, val at: Long) {
        var to = Long.MAX_VALUE
    }

    private val segments = ArrayList<Segment>()
    private val writer = Mp4Writer(file, scratch, mutableListOf(video), createdAtMs, 0)
    private var started = false

    private var audio: Mp4Track? = null
    private var audioFormat = -1
    private var audioSegment = 0
    private var audioBias = 0L
    private var biasedSegment: Segment? = null

    private var syncedBytes = 0L
    private var syncedUs = 0L

    val bytes get() = writer.end
    val closed get() = segments.last().to != Long.MAX_VALUE

    /** Fim do último trecho no relógio da sessão. */
    val endUs get() = segments.last().to

    fun setAudio(format: TrackFormat.Audio, index: Int) {
        val track = Mp4Track.of(format)
        audio = track
        audioFormat = index
        writer.tracks += track
        // Som que só abriu agora: o índice é repetido adiante, nunca reescrito por cima.
        if (started) writer.writeInit()
    }

    val hasAudio get() = audio != null

    fun open(fromUs: Long) {
        val at = segments.lastOrNull()?.let { it.at + it.to - it.from } ?: 0
        segments += Segment(fromUs, at)
    }

    fun close(toUs: Long) {
        val s = segments.last()
        s.to = maxOf(toUs, s.from + 1)
    }

    fun addVideo(timeUs: Long, size: Int, key: Boolean) {
        val s = segments.last()
        val at = ticks(s.at + maxOf(timeUs - s.from, 0), video.scale)
        // Tempo que não avança acontece no começo de um trecho aberto com quadros de antes dele.
        video.add(if (video.count == 0) at else maxOf(at, video.last + 1), size, key)
    }

    /** Põe a amostra na faixa, ou devolve `false` se ela cai em uma pausa ou antes do começo. */
    fun addAudio(timeUs: Long, size: Int, format: Int): Boolean {
        val track = audio ?: return false
        if (format != audioFormat) return false
        while (audioSegment < segments.size - 1 && timeUs >= segments[audioSegment].to) audioSegment++
        val s = segments[audioSegment]
        if (timeUs >= s.to) return false
        val into = Math.floorDiv((timeUs - s.from) * track.scale, 1_000_000L)
        if (into < -Mp4Track.AAC_FRAME / 2) return false
        val at = ticks(s.at, track.scale) + into
        // AAC só toca bem em uma grade exata de 1024: cada trecho começa na posição da grade mais próxima
        // do tempo certo, e o erro (até meia amostra, 11 ms) não se soma de uma pausa para outra.
        val grid = if (track.count == 0) 0 else track.last + Mp4Track.AAC_FRAME
        var off = at - grid
        val place = if (s !== biasedSegment) {
            if (off < -Mp4Track.AAC_FRAME / 2) return false
            val near = off <= Mp4Track.AAC_FRAME / 2
            audioBias = if (near) off else 0
            biasedSegment = s
            if (near) grid else at
        } else {
            off -= audioBias
            if (abs(off) <= GRID_NOISE) grid else maxOf(grid + off, track.last + 1)
        }
        track.add(place, size, true)
        return true
    }

    /** Grava o que foi acrescentado. [nowUs] é o tempo da sessão, para levar ao armazenamento de tempos em tempos. */
    fun flush(data: List<ByteBuffer>, nowUs: Long) {
        if (!started) {
            writer.writeInit()
            started = true
            syncedUs = nowUs
        }
        writer.flush(data)
        if (nowUs - syncedUs >= SYNC_US || writer.end - syncedBytes >= SYNC_BYTES) {
            file.sync()
            syncedUs = nowUs
            syncedBytes = writer.end
        }
    }

    /** Fecha o arquivo e o torna visível. O último trecho precisa estar fechado. */
    fun publish(): SavedVideo {
        // Um replay pode perder tudo no anel entre abrir o arquivo e começar a escrever.
        if (video.count == 0) throw IOException("o anel descartou os quadros")
        val s = segments.last()
        val end = ticks(s.at + s.to - s.from, video.scale)
        if (end > video.last) video.endAt(end)
        writer.finish()
        return file.publish(video.end * 1000 / video.scale, video.width, video.height)
    }

    /** Depois de uma falha: salva até o último fragmento bom. `null` se não havia nenhum quadro, e apaga. */
    fun salvage(): SavedVideo? {
        writer.rollback()
        if (video.count == 0) {
            file.discard()
            return null
        }
        writer.finish()
        return file.publish(video.end * 1000 / video.scale, video.width, video.height)
    }

    /** Larga o arquivo como está, ainda pendente: a próxima abertura do app tenta recuperar. */
    fun abandon() = file.close()

    private fun ticks(us: Long, scale: Int) = (us * scale + 500_000) / 1_000_000

    private companion object {
        const val SYNC_US = 10_000_000L
        const val SYNC_BYTES = 32L shl 20

        /** Diferença de carimbo tratada como arredondamento: 2 ms em 48 kHz. */
        const val GRID_NOISE = 96
    }
}
