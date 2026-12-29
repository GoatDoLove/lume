package lume.core

enum class Codec(val mime: String) {
    H264("video/avc"),
    HEVC("video/hevc"),
    AV1("video/av01"),
}

/** [shortSide] é a altura de um vídeo deitado; `null` usa o tamanho da tela. */
enum class Resolution(val shortSide: Int?) { P720(720), P1080(1080), NATIVE(null) }

enum class Quality { SMALL, BALANCED, BEST }

/**
 * AUTO acompanha a tela: quando ela gira, o arquivo atual fecha e outro começa no novo formato.
 * Os outros dois mantêm um arquivo só, com barras se a tela girar.
 */
enum class Orientation { AUTO, LANDSCAPE, PORTRAIT }

data class Settings(
    val resolution: Resolution = Resolution.P1080,
    val fps: Int = 60,
    val quality: Quality = Quality.BALANCED,
    val orientation: Orientation = Orientation.AUTO,
    /**
     * Captura só o app que o usuário escolher (Android 14+). Com a tela inteira, o Android 15+ esconde o texto
     * das notificações durante a sessão, e nenhum app comum pode desligar isso; com um app só, não esconde.
     */
    val oneApp: Boolean = false,
    /** Modo avançado. `null` é automático. */
    val codec: Codec? = null,
    /** Modo avançado. `null` calcula pela qualidade. */
    val bitrateKbps: Int? = null,
    val gameAudio: Boolean = true,
    val mic: Boolean = false,
    /** 0 a 200; 100 não altera. */
    val micVolume: Int = 100,
    val replay: Boolean = false,
    val replaySeconds: Int = 30,
) {
    /** Corrige valores fora da faixa, vindos de versão antiga ou arquivo mexido. */
    fun sanitized() = copy(
        fps = if (fps <= 30) 30 else 60,
        bitrateKbps = bitrateKbps?.coerceIn(BITRATE_KBPS),
        micVolume = micVolume.coerceIn(0, 200),
        replaySeconds = replaySeconds.coerceIn(REPLAY_SECONDS),
    )

    companion object {
        val BITRATE_KBPS = 1_000..100_000
        val REPLAY_SECONDS = 15..60
    }
}
