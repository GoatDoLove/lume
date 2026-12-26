package lume.core

/** O que um encoder do aparelho diz suportar. Montado no app a partir de MediaCodecInfo. */
data class EncoderCaps(
    val name: String,
    val codec: Codec,
    val hardware: Boolean,
    val maxBitrate: Int,
    val widthAlignment: Int,
    val heightAlignment: Int,
    val vbr: Boolean,
    /** Pergunta ao aparelho se tamanho e ritmo cabem juntos. */
    val supports: (width: Int, height: Int, fps: Int) -> Boolean,
)

/** Decisão final de como codificar. [width] e [height] já estão alinhados e na orientação da tela. */
data class VideoPlan(
    val encoder: String,
    val codec: Codec,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    val vbr: Boolean,
    val hardware: Boolean,
    /** Difere do pedido (outro codec, tamanho ou fps) porque o aparelho não suporta. */
    val reduced: Boolean,
)
