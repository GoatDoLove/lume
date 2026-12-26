package lume.core

import java.nio.ByteBuffer

/*
 * Tempo: todo `ptsUs` é CLOCK_MONOTONIC em microssegundos (System.nanoTime() / 1000), o mesmo relógio
 * do VirtualDisplay e de AudioRecord.getTimestamp(TIMEBASE_MONOTONIC). Ninguém desconta o início nem
 * as pausas antes de entregar a amostra: isso é trabalho só de [MediaOutput].
 */

enum class TrackKind { VIDEO, AUDIO }

/** Como o encoder converteu as cores, nos códigos do MP4 (ISO 23091-2). Dito errado, o vídeo abre com tons trocados. */
data class VideoColor(val primaries: Int, val transfer: Int, val matrix: Int, val fullRange: Boolean = false) {
    companion object {
        val BT709 = VideoColor(1, 1, 1)
        val BT601_625 = VideoColor(5, 6, 5)
        val BT601_525 = VideoColor(6, 6, 6)
    }
}

sealed interface TrackFormat {
    val kind: TrackKind

    /** [config]: H.264 = SPS+PPS e HEVC = VPS+SPS+PPS, em Annex B; AV1 = conteúdo do av1C. */
    class Video(
        val codec: Codec,
        val width: Int,
        val height: Int,
        val fps: Int,
        val config: ByteArray,
        val color: VideoColor = VideoColor.BT709,
    ) : TrackFormat {
        override val kind get() = TrackKind.VIDEO
    }

    /** AAC-LC. [config] é o AudioSpecificConfig. Cada amostra tem 1024 quadros de áudio. */
    class Audio(
        val sampleRate: Int,
        val channels: Int,
        val bitrate: Int,
        val config: ByteArray,
    ) : TrackFormat {
        override val kind get() = TrackKind.AUDIO
    }
}

/**
 * Entrada de amostras codificadas. Chamado de threads diferentes por faixa; não bloqueia em disco e
 * não aloca por amostra. O buffer só vale durante a chamada: leia de `position()` até `limit()`.
 */
interface SampleSink {
    /** Antes da primeira amostra da faixa. De novo em VIDEO = tela girou: a parte atual fecha e outra começa. */
    fun onFormat(format: TrackFormat)

    /** Vídeo chega em Annex B (H.264/HEVC) ou OBU (AV1), sem B-frames, tempos crescentes. */
    fun onSample(kind: TrackKind, data: ByteBuffer, ptsUs: Long, keyframe: Boolean)
}
