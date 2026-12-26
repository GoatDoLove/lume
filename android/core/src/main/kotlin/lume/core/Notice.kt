package lume.core

/** Todo aviso ao usuário passa por aqui e é traduzido em `ui/NoticeText.kt`. Não engula erros. */
enum class NoticeCode(
    /** Situação que dura (some sozinha quando se resolve), e não um acontecimento. */
    val ongoing: Boolean = false,
    /** Motivo de a sessão ter acabado sem o usuário pedir. */
    val stop: Boolean = false,
) {
    RECORDING_SAVED,
    REPLAY_SAVED,
    /** Um vídeo interrompido foi recuperado na abertura do app. */
    RECOVERED,
    /** Uma vez por arquivo; `detail` = nome. As próximas aberturas tentam de novo caladas. */
    RECOVERY_FAILED,
    /** Nem deu para procurar vídeos interrompidos. */
    RECOVERY_UNCHECKED,

    START_DENIED,
    START_NO_ENCODER,
    START_FAILED,

    STOP_SCREEN_LOCKED(stop = true),
    /** O sistema ou outro app encerrou a captura, inclusive pelo botão da barra de status. */
    STOP_BY_SYSTEM(stop = true),
    STOP_LOW_SPACE(stop = true),
    STOP_VIDEO_FAILED(stop = true),
    STOP_WRITE_FAILED(stop = true),

    /** O sistema entrega silêncio: outro app (chamada, chat do jogo) ficou com o microfone. */
    MIC_SILENCED(ongoing = true),
    MIC_UNAVAILABLE(ongoing = true),
    /** Nada além de silêncio do jogo há um tempo: ele pode bloquear a captura, ou estar mudo mesmo. */
    GAME_AUDIO_SILENT(ongoing = true),
    GAME_AUDIO_UNAVAILABLE(ongoing = true),
    AUDIO_FAILED(ongoing = true),

    /** O aparelho não suporta o pedido; `detail` diz o que está sendo usado. */
    VIDEO_REDUCED,
    /** Sem encoder de hardware que sirva: o processador codifica e o jogo pode perder desempenho. */
    SOFTWARE_ENCODER,
    /** Sem memória para a duração pedida; `detail` = segundos que cabem. */
    REPLAY_SHORTENED,
    REPLAY_EMPTY,
    REPLAY_FAILED,
    REPLAY_LOW_SPACE,
    EMPTY_RECORDING,
    /** O armazenamento não acompanhou e faltam quadros; `detail` = quantos. */
    FRAMES_LOST,
}

data class Notice(val code: NoticeCode, val detail: String = "")
