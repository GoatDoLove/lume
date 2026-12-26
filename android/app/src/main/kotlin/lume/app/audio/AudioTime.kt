package lume.app.audio

import java.util.concurrent.locks.LockSupport

/** Relógio, espera e threads da sessão. Os testes trocam por tempo virtual. */
internal interface AudioTime {
    /** CLOCK_MONOTONIC. */
    fun now(): Long

    /** Dorme até [ns] passarem ou até [wake]; pode acordar antes. */
    fun park(ns: Long)
    fun wake(thread: Thread)
    fun thread(name: String, body: () -> Unit): Thread

    object System : AudioTime {
        override fun now() = java.lang.System.nanoTime()
        override fun park(ns: Long) = LockSupport.parkNanos(this, ns)
        override fun wake(thread: Thread) = LockSupport.unpark(thread)
        override fun thread(name: String, body: () -> Unit) = Thread(body, name)
    }
}

/** Quanto quem chama start() e stop() pode esperar, em tempo real. */
internal class AudioWaits(
    val openMs: Long = 700,
    /** Para o mixador entregar o fim; cobre [sourceMs] por fonte mais o escoamento do encoder. */
    val stopMs: Long = 3_000,
    /** Para uma fonte fazer a última leitura e fechar. */
    val sourceMs: Long = 300,
)
