package lume.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Escolhe encoder, tamanho, ritmo e bitrate para uma tela de [displayWidth] × [displayHeight].
 * Encoder de software só existe como último recurso (sem nenhum de hardware que sirva): H.264, até 720p30,
 * com aviso SOFTWARE_ENCODER. `null` se nem isso serve. Função pura.
 *
 * Sem suporte ao pedido, cede nesta ordem: codec, fps, resolução. Um codec diferente quase não se nota;
 * o tamanho é o que mais aparece.
 */
fun planVideo(settings: Settings, displayWidth: Int, displayHeight: Int, encoders: List<EncoderCaps>): VideoPlan? {
    if (displayWidth <= 0 || displayHeight <= 0) return null
    val longSide = max(displayWidth, displayHeight)
    val shortSide = min(displayWidth, displayHeight)
    val portrait = when (settings.orientation) {
        Orientation.AUTO -> displayHeight > displayWidth
        Orientation.LANDSCAPE -> false
        Orientation.PORTRAIT -> true
    }
    val wanted = min(settings.resolution.shortSide ?: shortSide, shortSide)
    val steps = steps(wanted, shortSide, longSide)

    fun plan(encoder: EncoderCaps, step: Int, fps: Int): VideoPlan? {
        val (width, height) = fit(step, shortSide, longSide, portrait, encoder)
        if (width <= 0 || height <= 0 || !encoder.supports(width, height, fps)) return null
        return VideoPlan(
            encoder = encoder.name,
            codec = encoder.codec,
            width = width,
            height = height,
            fps = fps,
            bitrate = bitrate(settings, encoder, width, height, fps),
            vbr = encoder.vbr,
            hardware = encoder.hardware,
            reduced = step != wanted || fps != settings.fps ||
                (settings.codec != null && settings.codec != encoder.codec),
        )
    }

    val hardware = preferred(settings.codec, encoders.filter { it.hardware })
    for (step in steps) {
        for (fps in listOf(settings.fps, 30).distinct()) {
            for (encoder in hardware) plan(encoder, step, fps)?.let { return it }
        }
    }
    val software = encoders.filter { !it.hardware && it.codec == Codec.H264 }.sortedByDescending { it.vbr }
    for (step in steps(min(wanted, SOFTWARE_SHORT_SIDE), shortSide, longSide)) {
        for (encoder in software) plan(encoder, step, min(settings.fps, 30))?.let { return it }
    }
    return null
}

/** Para a interface. O som é AAC a 192 kbps; megabyte de 10⁶ bytes, como o Android mostra. */
fun estimateMegabytesPerMinute(plan: VideoPlan, hasAudio: Boolean): Int =
    ((plan.bitrate.toLong() + if (hasAudio) AUDIO_BITRATE else 0) * 60 / 8 / 1_000_000.0).roundToInt()

/** Por exemplo, "HEVC 1080p 30". Vai no `detail` de VIDEO_REDUCED. */
fun VideoPlan.describe(): String {
    val name = if (codec == Codec.H264) "H.264" else codec.name
    return "$name ${min(width, height)}p $fps"
}

private const val SOFTWARE_SHORT_SIDE = 720
private const val AUDIO_BITRATE = 160_000

/**
 * Encoders na ordem de tentativa. Automático não inclui AV1 e só prefere HEVC com VBR: em taxa constante
 * o ganho sobre o H.264 some. Pedido explícito vem primeiro, com o automático de reserva.
 */
private fun preferred(asked: Codec?, encoders: List<EncoderCaps>): List<EncoderCaps> {
    val byVbr = encoders.sortedByDescending { it.vbr }
    val automatic = byVbr.filter { it.codec == Codec.HEVC && it.vbr } +
        byVbr.filter { it.codec == Codec.H264 } +
        byVbr.filter { it.codec == Codec.HEVC && !it.vbr }
    return (byVbr.filter { it.codec == asked } + automatic).distinct()
}

/**
 * Lados menores a tentar, do pedido para baixo. Além dos usuais, os que põem o lado maior em 1920 e 1280:
 * muitos encoders param aí, e em telas compridas 1080p e 720p passariam disso.
 */
private fun steps(wanted: Int, shortSide: Int, longSide: Int): List<Int> {
    val lower = listOf(1440, 1080, 720, 480, 1920 * shortSide / longSide, 1280 * shortSide / longSide)
    return listOf(wanted) + lower.filter { it in 1 until wanted }.distinct().sortedDescending()
}

/** Largura e altura alinhadas, sem ampliar e com a proporção da tela até onde o alinhamento deixa. */
private fun fit(step: Int, shortSide: Int, longSide: Int, portrait: Boolean, encoder: EncoderCaps): Pair<Int, Int> {
    // 4:2:0 exige lados pares mesmo que o encoder declare 1.
    val alignX = max(2, encoder.widthAlignment)
    val alignY = max(2, encoder.heightAlignment)
    val shortAlign = if (portrait) alignX else alignY
    val longAlign = if (portrait) alignY else alignX
    val short = step / shortAlign * shortAlign
    val ideal = short.toDouble() * longSide / shortSide
    val long = min((ideal / longAlign).roundToInt() * longAlign, longSide / longAlign * longAlign)
    return if (portrait) short to long else long to short
}

/**
 * Referência: 10 Mb/s em H.264 1080p30, um pouco acima dos 8 que o YouTube pede no envio, porque jogo tem
 * mais movimento e o encoder do celular é mais simples que um de estúdio. O resto segue a mesma tabela:
 * o dobro de fps custa 1,5 vez (quadros vizinhos se parecem mais) e a área entra com expoente 0,85 (metade
 * em 720p, 1,6 vez em 1440p). HEVC e AV1 em hardware rendem perto de 35% e 45% a menos que H.264.
 */
private fun bitrate(settings: Settings, encoder: EncoderCaps, width: Int, height: Int, fps: Int): Int {
    val ceiling = if (encoder.maxBitrate > 0) encoder.maxBitrate else Int.MAX_VALUE
    settings.bitrateKbps?.let { return min(it.toLong() * 1000, ceiling.toLong()).toInt() }
    val area = (width.toDouble() * height / (1920 * 1080)).pow(0.85)
    val rate = (fps / 30.0).pow(0.585)
    val codec = when (encoder.codec) {
        Codec.H264 -> 1.0
        Codec.HEVC -> 0.65
        Codec.AV1 -> 0.55
    }
    val quality = when (settings.quality) {
        Quality.SMALL -> 0.5
        Quality.BALANCED -> 1.0
        Quality.BEST -> 2.0
    }
    val kbps = max(1_000.0, 10_000 * area * rate * codec * quality)
    return min((kbps / 100).roundToInt() * 100_000, ceiling)
}
