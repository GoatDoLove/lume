package lume.app.storage

import android.app.ActivityManager
import android.content.Context
import android.os.SharedMemory
import android.system.ErrnoException
import android.util.Log
import lume.core.MediaOutput
import lume.core.OutputListener
import lume.core.RingOutput
import java.nio.ByteBuffer

class OpenedOutput(
    val output: MediaOutput,
    /** Segundos de replay que couberam na memória; 0 sem replay. */
    val replaySeconds: Int,
)

/**
 * Monta a saída. O anel fica em memória compartilhada, fora do heap Java: `ByteBuffer.allocateDirect` no
 * Android sai do heap, que é pequeno e faria o coletor trabalhar. As páginas só ocupam RAM ao serem usadas.
 */
fun openOutput(
    context: Context,
    videoBitrate: Int,
    replaySeconds: Int,
    listener: OutputListener,
): OpenedOutput {
    val ram = ActivityManager.MemoryInfo()
    context.getSystemService(ActivityManager::class.java).getMemoryInfo(ram)
    var plan = planRing(videoBitrate, replaySeconds, ram.totalMem, ram.availMem - ram.threshold)
    while (true) {
        val memory = try {
            mapRing(plan.bytes)
        } catch (e: ErrnoException) {
            if (plan.bytes <= MIN_RING_BYTES) throw e
            Log.w("Lume", "anel de ${plan.bytes} bytes recusado", e)
            plan = planRing(videoBitrate, plan.replaySeconds, ceiling = plan.bytes / 2L)
            continue
        }
        val output = RingOutput(MediaStoreFiles(context), listener, memory, plan.replaySeconds)
        return OpenedOutput(OwningOutput(output, memory), plan.replaySeconds)
    }
}

internal class RingPlan(val bytes: Int, val replaySeconds: Int)

private const val MB = 1L shl 20
private const val MIN_RING_BYTES = 12 * 1024 * 1024

/** Quanto o disco pode parar sem perder quadro quando não há replay. */
private const val STALL_SECONDS = 8

/** Além do pedido: um intervalo entre quadros-chave e a folga do próprio anel. */
private const val EXTRA_SECONDS = 3

/**
 * O teto é 1/16 da RAM e um terço do que está livre: o jogo precisa do resto. O limite por app do Android 17
 * (a partir de 1/4 da RAM fora da tela, só para memória anônima) fica bem longe.
 */
internal fun planRing(videoBitrate: Int, replaySeconds: Int, totalRam: Long, freeRam: Long): RingPlan =
    planRing(videoBitrate, replaySeconds, ceiling = minOf(totalRam / 16, freeRam / 3))

private fun planRing(videoBitrate: Int, replaySeconds: Int, ceiling: Long): RingPlan {
    // O encoder passa um pouco do bitrate pedido; o som e a folga do anel levam mais um tanto.
    val perSecond = videoBitrate / 8L * 5 / 4 + 48_000
    val limit = ceiling.coerceIn(MIN_RING_BYTES.toLong(), 1024 * MB)
    val wanted = perSecond * maxOf(if (replaySeconds > 0) replaySeconds + EXTRA_SECONDS else 0, STALL_SECONDS)
    val bytes = wanted.coerceIn(MIN_RING_BYTES.toLong(), limit)
    val fits = (bytes / perSecond - EXTRA_SECONDS).toInt().coerceAtLeast(1)
    return RingPlan(bytes.toInt(), minOf(replaySeconds, fits))
}

/** O mapeamento continua válido depois de fechar o descritor. */
private fun mapRing(bytes: Int): ByteBuffer = SharedMemory.create("lume-anel", bytes).use { it.mapReadWrite() }

/** Depois de [close] o anel não toca mais na memória, então só aí ela pode ser devolvida. */
private class OwningOutput(private val output: RingOutput, private val memory: ByteBuffer) : MediaOutput by output {
    private var closed = false

    @Synchronized
    override fun close() {
        if (closed) return
        output.close()
        closed = true
        SharedMemory.unmap(memory)
    }
}
