package lume.app.audio

/**
 * Tempo que só anda quando todas as threads da sessão estão dormindo, e então salta para o próximo
 * despertar, uma thread por vez: o resultado não depende da carga da máquina.
 */
internal class VirtualTime : AudioTime {
    private val lock = Any() as Object
    private val asleep = HashMap<Thread, Long>()
    private val permits = HashSet<Thread>()
    private val woken = HashSet<Thread>()
    private val threads = mutableListOf<Thread>()
    private var alive = 0
    private var now = 1_000_000_000_000L

    /**
     * Até onde pode andar. [wake] só vem da parada, para todas as threads: depois da última ninguém mais
     * conduz o relógio. Antes dela ele fica parado, senão uma fonte ainda dormindo leria além da parada.
     */
    private var limit = now

    override fun now() = synchronized(lock) { now }

    override fun park(ns: Long): Unit = synchronized(lock) {
        val me = Thread.currentThread()
        if (permits.remove(me)) return
        asleep[me] = now + ns
        settle()
        while (me in asleep) lock.wait()
    }

    override fun wake(thread: Thread) = synchronized(lock) {
        woken += thread
        if (woken.containsAll(threads)) limit = Long.MAX_VALUE
        if (asleep.remove(thread) == null) permits += thread
        settle()
    }

    override fun thread(name: String, body: () -> Unit): Thread {
        synchronized(lock) { alive++ }
        return Thread({ try { body() } finally { leave() } }, name).also { threads += it }
    }

    /** Todas as threads criadas aqui acabaram. */
    fun allEnded() = threads.none { it.isAlive }

    /** A thread atual fica presa em [block]; o tempo dos outros segue. */
    fun <T> outside(block: () -> T): T {
        leave()
        try {
            return block()
        } finally {
            synchronized(lock) { alive++ }
        }
    }

    /** Roda a sessão por [ms] e volta com todos dormindo. */
    fun advance(ms: Long) = synchronized(lock) {
        limit = now + ms * 1_000_000
        settle()
        val giveUp = System.nanoTime() + 60_000_000_000L
        while (asleep.size < alive || asleep.values.any { it <= limit }) {
            check(System.nanoTime() < giveUp) { "a sessão travou: $asleep" }
            lock.wait(1000)
        }
        now = limit
    }

    private fun leave() = synchronized(lock) {
        alive--
        settle()
    }

    private fun settle() {
        if (alive > 0 && asleep.size == alive) {
            val (thread, at) = asleep.entries.minWith(compareBy({ it.value }, { it.key.name }))
            if (at <= limit) {
                now = maxOf(now, at)
                asleep.remove(thread)
            }
        }
        lock.notifyAll()
    }
}
