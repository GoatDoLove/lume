package lume.core

import java.io.Closeable
import java.nio.ByteBuffer

/** Arquivo com acesso por posição. Implementado sobre um item do MediaStore no app e sobre um arquivo nos testes. */
interface MediaFile : Closeable {
    val size: Long

    /** Escreve tudo ou lança IOException. */
    fun write(position: Long, data: ByteBuffer)

    /** Bytes lidos, ou -1 no fim. */
    fun read(position: Long, into: ByteBuffer): Int
    fun truncate(size: Long)

    /** Leva ao armazenamento de fato (fsync). */
    fun sync()
}

enum class VideoKind { RECORDING, REPLAY }

/** Um vídeo pronto e visível na galeria. */
data class SavedVideo(
    val uri: String,
    val name: String,
    val kind: VideoKind,
    val durationMs: Long,
    val bytes: Long,
    val width: Int,
    val height: Int,
    val takenAtMs: Long,
)

/** Arquivo ainda pendente: invisível para a galeria até [publish]. */
interface PendingVideo : MediaFile {
    /** Fecha e torna visível. */
    fun publish(durationMs: Long, width: Int, height: Int): SavedVideo

    /** Fecha e apaga. Só para arquivo sem nenhum quadro. */
    fun discard()
}

interface OutputFiles {
    fun create(kind: VideoKind): PendingVideo
    fun freeBytes(): Long
}

/** Chamado na thread de escrita; quem recebe não pode demorar. */
interface OutputListener {
    /** A gravação começou ou vai continuar: peça um quadro-chave ao encoder. */
    fun onKeyframeNeeded()

    /** Uma parte ficou pronta (fim da gravação ou tela girada). */
    fun onSaved(video: SavedVideo)

    /** Fim da gravação, depois do último [onSaved]. [problem] diz por que terminou mal, se terminou. */
    fun onRecordingEnded(problem: Notice?)

    /** Replay salvo, ou [problem] dizendo por que não (REPLAY_EMPTY, REPLAY_LOW_SPACE, REPLAY_FAILED). */
    fun onReplayEnded(problem: Notice?)

    /** A gravação não pode continuar (STOP_LOW_SPACE, STOP_WRITE_FAILED). Quem recebe encerra a sessão. */
    fun onFailure(problem: Notice)
}

data class OutputStats(
    /** Tempo gravado, sem as pausas, somando as partes. */
    val recordedUs: Long = 0,
    val recordedBytes: Long = 0,
    val replayUs: Long = 0,
)

/**
 * Recebe amostras de vídeo e som, guarda os últimos segundos em RAM e grava. Os comandos voltam na
 * hora; o trabalho de disco é de uma thread própria e o resultado vem em [OutputListener].
 */
interface MediaOutput : SampleSink, Closeable {
    fun beginRecording()
    fun pauseRecording()
    fun resumeRecording()
    fun endRecording()

    /** Salva os últimos segundos sem interromper a gravação. */
    fun saveReplay()
    val stats: OutputStats

    /** Termina a gravação em curso e replays pedidos, publica tudo e só então volta. Não chame na thread principal. */
    override fun close()
}
