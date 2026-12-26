package lume.core

import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * [MediaOutput] sobre um anel em RAM, que é ao mesmo tempo o replay e a fila entre encoders e disco.
 *
 * Os encoders copiam cada amostra uma vez para o anel e voltam. Uma thread acorda a cada ~2 s, quando há um
 * fragmento inteiro, e o grava direto da memória do anel em poucas escritas grandes. Se o disco travar, o
 * anel absorve; se ele encher, quadros são descartados até o próximo quadro-chave: nunca se espera o disco.
 *
 * Gravação e replay são a mesma coisa ([Take]): um cursor que anda pelo anel. A gravação passa na frente e
 * seus dados não saem do anel antes de ir ao disco; o replay perde os dele se faltar lugar.
 */
class RingOutput(
    private val files: OutputFiles,
    private val listener: OutputListener,
    /** Só desta saída até [close] voltar. De preferência fora do heap. */
    memory: ByteBuffer,
    private val replaySeconds: Int,
    /** O relógio das amostras. */
    private val clock: () -> Long = { System.nanoTime() / 1000 },
) : MediaOutput {
    private val lock = ReentrantLock()
    private val work = lock.newCondition()

    private val video: RingTrack
    private val audio: RingTrack

    // Só a thread de escrita: posição e limite próprios, sobre a mesma memória.
    private val videoView: ByteBuffer
    private val audioView: ByteBuffer
    private val videoPieces = BitstreamPieces()
    private val audioPieces = BitstreamPieces()

    // Tudo daqui até `closing` é guardado por `lock`. Os formatos nunca saem: há um por giro de tela.
    private val videoFormats = ArrayList<TrackFormat.Video>()
    private val audioFormats = ArrayList<TrackFormat.Audio>()
    private val takes = ArrayList<Take>(4)
    private var recording: Take? = null
    private var dropping = false
    private var keyframeWanted = false
    private var totals = Totals()
    private var closing = false

    @Volatile
    private var videoCodec: Codec? = null

    private val scratch = ByteBuffer.allocateDirect(64 * 1024)
    private val fragmentBytes: Int
    private val videoSoftBytes: Int
    private val writer: Thread

    init {
        val audioBytes = minOf((replaySeconds + 12) * AUDIO_BYTES_PER_SECOND, memory.capacity() / 8)
        val videoBytes = memory.capacity() - audioBytes
        video = RingTrack(slice(memory, 0, videoBytes), VIDEO_ENTRIES)
        audio = RingTrack(slice(memory, videoBytes, audioBytes), AUDIO_ENTRIES)
        videoView = video.memory.duplicate()
        audioView = audio.memory.duplicate()
        fragmentBytes = minOf(8 shl 20, videoBytes / 4)
        // A folga recebe o que chega enquanto a thread de escrita segura o replay mais antigo.
        videoSoftBytes = videoBytes - videoBytes / 8
        writer = thread(name = "lume-escrita") { run() }
    }

    private enum class Mode {
        /** Esperando um quadro-chave para abrir um trecho; ou em pausa. */
        SEEK,

        /** Trecho aberto. */
        OPEN,

        /** Arquivo com o último trecho fechado, esperando o som que ainda está a caminho. */
        TAIL,
    }

    private enum class CutKind { PAUSE, RESUME, END }

    /** Um comando, no ponto do fluxo em que chegou. */
    private class Cut(val kind: CutKind, val sample: Long, val timeUs: Long)

    private class Take(val kind: VideoKind, var video: Long, var audio: Long, var sinceUs: Long) {
        // Guardados por `lock`; só a thread de escrita muda `mode`, `paused`, `retry` e os cursores
        // (fora o descarte de um replay que ela não está gravando agora).
        val cuts = ArrayDeque<Cut>()
        var mode = Mode.SEEK
        var paused = false
        var ending = false
        var busy = false
        var lost = 0L

        /** Perdeu dados no meio: pula até o próximo quadro-chave. */
        var gap = false

        /** Ainda pode começar pelo último quadro-chave do anel, se nenhum novo chegar. */
        var fallback = true

        /** Em SEEK e TAIL, até quando esperar. */
        var deadlineUs = sinceUs + KEYFRAME_WAIT_US

        // Só da thread de escrita.
        var part: OutputPart? = null
        var saved = 0
    }

    private class Totals {
        var closedUs = 0L

        /** Começo do trecho aberto, ou -1. */
        var openUs = -1L

        /** Quando um comando parou o relógio antes de a escrita chegar lá, ou -1. */
        var stoppedUs = -1L
        var finishedBytes = 0L
        var partBytes = 0L
    }

    // Entrada

    override fun onFormat(format: TrackFormat) = lock.withLock {
        when (format) {
            is TrackFormat.Video -> {
                videoCodec = format.codec
                videoFormats += format
                // O que restava de um descarte era do formato anterior.
                dropping = true
            }
            is TrackFormat.Audio -> {
                val last = audioFormats.lastOrNull()
                val same = last != null && last.sampleRate == format.sampleRate &&
                    last.channels == format.channels && last.config.contentEquals(format.config)
                if (!same) audioFormats += format
            }
        }
    }

    override fun onSample(kind: TrackKind, data: ByteBuffer, ptsUs: Long, keyframe: Boolean) {
        // A busca pelos códigos de início é o trabalho maior; fica fora da trava.
        val pieces = if (kind == TrackKind.VIDEO) videoPieces else audioPieces
        pieces.scan(if (kind == TrackKind.VIDEO) checkNotNull(videoCodec) { "vídeo antes do formato" } else null, data)
        if (pieces.size == 0) return
        lock.withLock {
            if (closing) return
            if (kind == TrackKind.VIDEO) addVideo(pieces, data, ptsUs, keyframe) else addAudio(pieces, data, ptsUs)
            for (i in takes.indices) {
                if (due(takes[i])) {
                    work.signal()
                    break
                }
            }
        }
    }

    private fun addVideo(pieces: BitstreamPieces, data: ByteBuffer, ptsUs: Long, key: Boolean) {
        if (dropping && !key) return lose()
        val at = video.reserve(pieces.size, pin(true) { it.video })
        moveReplays()
        if (at < 0) {
            dropping = true
            return lose()
        }
        dropping = false
        pieces.copy(data, video.memory, at)
        video.commit(at, pieces.size, ptsUs, key, videoFormats.lastIndex)
        video.trim(pin(false) { it.video }, replaySeconds * 1_000_000L, videoSoftBytes)
    }

    private fun addAudio(pieces: BitstreamPieces, data: ByteBuffer, ptsUs: Long) {
        check(audioFormats.isNotEmpty()) { "som antes do formato" }
        val at = audio.reserve(pieces.size, pin(true) { it.audio })
        moveReplays()
        // Sem lugar, o disco está parado há muito tempo e o vídeo já foi descartado também: fica silêncio.
        if (at < 0) return
        pieces.copy(data, audio.memory, at)
        audio.commit(at, pieces.size, ptsUs, true, audioFormats.lastIndex)
        audio.trim(pin(false) { it.audio }, (replaySeconds + AUDIO_EXTRA_SECONDS) * 1_000_000L, audio.capacity)
    }

    /** A amostra mais antiga em uso. [hard]: só o que não se pode perder de jeito nenhum. */
    private inline fun pin(hard: Boolean, cursor: (Take) -> Long): Long {
        var pin = Long.MAX_VALUE
        for (i in takes.indices) {
            val t = takes[i]
            if (!hard || t.busy || t.kind == VideoKind.RECORDING) pin = minOf(pin, cursor(t))
        }
        return pin
    }

    private fun moveReplays() {
        for (i in takes.indices) {
            val t = takes[i]
            if (t.video < video.tail) {
                if (t.mode == Mode.OPEN) {
                    t.lost += maxOf(minOf(video.tail, t.cuts.last().sample) - t.video, 0)
                    t.gap = true
                }
                t.video = video.tail
            }
            if (t.audio < audio.tail) t.audio = audio.tail
        }
    }

    private fun lose() {
        val r = recording ?: return
        if (r.cuts.lastOrNull()?.kind != CutKind.PAUSE && !r.paused) r.lost++
    }

    // Comandos

    override fun beginRecording(): Unit = lock.withLock {
        if (closing || recording != null) return
        val now = clock()
        totals = Totals()
        recording = Take(VideoKind.RECORDING, video.head, audio.since(now - AUDIO_LATENCY_US), now).also { takes += it }
        askKeyframe()
    }

    override fun pauseRecording() = cut(CutKind.PAUSE)

    override fun resumeRecording() = cut(CutKind.RESUME)

    override fun endRecording() = cut(CutKind.END)

    private fun cut(kind: CutKind): Unit = lock.withLock {
        val r = recording ?: return
        val now = clock()
        cut(r, kind, if (kind == CutKind.RESUME) now else maxOf(now, video.newest + 1))
        when (kind) {
            CutKind.RESUME -> askKeyframe()
            CutKind.PAUSE -> totals.stoppedUs = now
            CutKind.END -> {
                totals.stoppedUs = now
                recording = null
            }
        }
    }

    private fun cut(take: Take, kind: CutKind, timeUs: Long) {
        take.cuts += Cut(kind, video.head, timeUs)
        work.signal()
    }

    private fun askKeyframe() {
        keyframeWanted = true
        work.signal()
    }

    override fun saveReplay(): Unit = lock.withLock {
        if (closing) return
        val now = clock()
        val from = now - replaySeconds * 1_000_000L
        val key = video.keyAt(from)
        val first = if (key < 0) video.head else key
        // Com a tela parada o quadro-chave pode ser muito mais antigo que o pedido: vale como imagem inicial.
        val since = if (key < 0) now else maxOf(video.time(key), from - EARLY_KEY_US)
        val take = Take(VideoKind.REPLAY, first, audio.since(since - AUDIO_FRAME_US), since)
        take.fallback = false
        takes += take
        cut(take, CutKind.END, maxOf(now, video.newest + 1))
    }

    override val stats: OutputStats
        get() = lock.withLock {
            val t = totals
            val now = clock()
            val open = if (t.openUs < 0) 0 else (if (t.stoppedUs >= 0) t.stoppedUs else now) - t.openUs
            val key = video.firstKey()
            val replay = if (replaySeconds == 0 || key < 0) 0 else now - video.time(key)
            OutputStats(
                recordedUs = t.closedUs + maxOf(open, 0),
                recordedBytes = t.finishedBytes + t.partBytes + (recording?.let { video.bytesSince(it.video) } ?: 0),
                replayUs = replay.coerceIn(0, replaySeconds * 1_000_000L),
            )
        }

    override fun close() {
        lock.withLock {
            val r = recording
            if (!closing && r != null) {
                val now = clock()
                // A captura parou um pouco antes de close(): o fim do som diz quando.
                val audioEnd = audio.newest + AUDIO_FRAME_US
                val end = if (audioEnd > now - CLOSE_LAG_US) minOf(audioEnd, now) else now
                cut(r, CutKind.END, maxOf(end, video.newest + 1))
                totals.stoppedUs = end
                recording = null
            }
            closing = true
            work.signal()
        }
        writer.join()
    }

    // Escrita

    private fun run() {
        while (true) {
            var take: Take? = null
            val ask = lock.withLock {
                while (!keyframeWanted) {
                    take = next()
                    if (take != null) break
                    if (closing && takes.isEmpty()) return
                    await()
                }
                take?.busy = true
                keyframeWanted.also { keyframeWanted = false }
            }
            if (ask) listener.onKeyframeNeeded()
            val t = take ?: continue
            try {
                step(t)
            } catch (e: Exception) {
                fail(t, e)
            }
            lock.withLock {
                t.busy = false
                // O disco voltou a andar: não espera o próximo quadro-chave do intervalo normal.
                if (dropping && video.bytesSince(oldestPinned()) < videoSoftBytes / 2) keyframeWanted = !closing
            }
        }
    }

    private fun oldestPinned() = minOf(pin(true) { it.video }, video.head)

    /** Gravação primeiro: o replay já está seguro na RAM. */
    private fun next(): Take? =
        takes.firstOrNull { it.kind == VideoKind.RECORDING && ready(it) } ?: takes.firstOrNull { ready(it) }

    private fun ready(t: Take) = closing || due(t) || waits(t) && clock() >= t.deadlineUs

    private fun waits(t: Take) = t.mode == Mode.TAIL || t.mode == Mode.SEEK && !t.paused && t.fallback

    private fun await() {
        var wait = Long.MAX_VALUE
        for (t in takes) if (waits(t)) wait = minOf(wait, t.deadlineUs - clock())
        if (wait == Long.MAX_VALUE) work.await() else work.await(maxOf(wait, 1000), TimeUnit.MICROSECONDS)
    }

    /** Vale acordar a thread de escrita? Chamado a cada amostra: só contas. */
    private fun due(t: Take): Boolean {
        if (t.mode == Mode.TAIL) return audioArrived(t)
        if (t.cuts.isNotEmpty()) return true
        val bytes = video.bytesSince(t.video)
        val sound = if (t.audio < audio.head) audio.newest - audio.time(t.audio) else 0
        if (t.mode == Mode.SEEK) return !t.paused && video.lastKey >= t.video || bytes >= fragmentBytes || sound >= SEEK_AUDIO_US
        if (t.video >= video.head) return sound >= FRAGMENT_US
        val first = video.time(t.video)
        return bytes >= fragmentBytes || sound >= FRAGMENT_US || video.newest - first >= FRAGMENT_US ||
            video.lastKey > t.video && video.time(video.lastKey) - first >= MIN_FRAGMENT_US
    }

    private fun audioArrived(t: Take): Boolean {
        val part = t.part ?: return true
        return audioFormats.isEmpty() || audio.newest + AUDIO_FRAME_US >= part.endUs
    }

    /** Um passo curto de [t]: no máximo um fragmento, para a gravação e o replay se alternarem. */
    private fun step(t: Take) {
        val cut: Cut?
        val videoEnd: Long
        val audioEnd: Long
        val newestAudio: Long
        lock.withLock {
            cut = t.cuts.firstOrNull()
            // Um replay pode ter perdido até quadros de depois do próprio fim.
            videoEnd = if (cut == null) video.head else maxOf(cut.sample, t.video)
            audioEnd = audio.head
            newestAudio = audio.newest
        }
        when (t.mode) {
            Mode.SEEK -> seek(t, cut, videoEnd, audioEnd, newestAudio)
            Mode.OPEN -> fragment(t, cut, videoEnd, audioEnd)
            Mode.TAIL -> tail(t, audioEnd)
        }
    }

    private fun seek(t: Take, cut: Cut?, end: Long, audioEnd: Long, newestAudio: Long) {
        var i = t.video
        while (i < end && (t.paused || !video.key(i))) i++
        if (i < end) {
            lock.withLock { t.video = i }
            return open(t, i)
        }
        // Som recente pode ser do trecho que ainda vai abrir, e um comando à espera pode abri-lo no passado.
        writeAudio(t, audioEnd, if (cut == null) newestAudio - AUDIO_LATENCY_US else Long.MIN_VALUE, skip = true)
        val late = cut != null || clock() >= t.deadlineUs
        val back = lock.withLock {
            t.video = i
            // Tela parada não gera quadro, nem encoder que ignora o pedido gera quadro-chave: começa pelo
            // último do anel, com os quadros até o comando espremidos no primeiro instante.
            val key = video.lastKey
            val usable = !t.paused && t.fallback && late && key >= video.tail && key < i &&
                (cut == null || cut.timeUs > t.sinceUs)
            if (late) t.fallback = false
            if (usable) t.video = key
            usable
        }
        if (back) return open(t, t.video)
        if (cut != null) apply(t, cut)
    }

    private fun open(t: Take, key: Long) {
        val format = video.format(key)
        val old = t.part
        if (old != null && old.format != format) return wait(t)
        val part = old ?: create(t, format).also { t.part = it }
        val from = maxOf(video.time(key), t.sinceUs)
        part.open(from)
        lock.withLock {
            t.mode = Mode.OPEN
            if (t.kind == VideoKind.RECORDING && t.isCurrent()) totals.openUs = from
        }
    }

    /** A gravação a que `totals` se refere: a última começada. */
    private fun Take.isCurrent() = recording === this || recording == null && takes.last { it.kind == VideoKind.RECORDING } === this

    private fun create(t: Take, format: Int): OutputPart {
        val info: TrackFormat.Video
        val sound: TrackFormat.Audio?
        val soundIndex: Int
        val waiting: Long
        lock.withLock {
            info = videoFormats[format]
            sound = audioFormats.lastOrNull()
            soundIndex = audioFormats.lastIndex
            waiting = video.bytesSince(t.video)
        }
        val track = Mp4Track.of(info) ?: throw Stop(NoticeCode.STOP_VIDEO_FAILED, "sem parâmetros de ${info.codec}")
        checkSpace(if (t.kind == VideoKind.REPLAY) waiting else 0)
        val part = OutputPart(files.create(t.kind), scratch, format, track, System.currentTimeMillis())
        if (sound != null) part.setAudio(sound, soundIndex)
        return part
    }

    private fun checkSpace(needed: Long) {
        if (files.freeBytes() < MIN_FREE_BYTES + needed) throw Stop(NoticeCode.STOP_LOW_SPACE)
    }

    private fun fragment(t: Take, cut: Cut?, end: Long, audioEnd: Long) {
        val part = checkNotNull(t.part)
        var i = t.video
        if (t.gap) {
            while (i < end && !video.key(i)) i++
            lock.withLock { t.gap = i == end && cut == null }
        }
        val data = Regions(videoView)
        var next = i
        var bytes = 0L
        while (next < end && video.format(next) == part.format) {
            val size = video.size(next)
            if (next > i && bytes + size > fragmentBytes) break
            if (video.key(next) && video.time(next) - video.time(i) >= MIN_FRAGMENT_US) break
            part.addVideo(video.time(next), size, video.key(next))
            data.add(video.offset(next), size)
            bytes += size
            next++
        }
        val turned = next < end && video.format(next) != part.format
        val finished = next == end && cut != null
        val until = when {
            next < end -> video.time(next)
            cut != null -> cut.timeUs
            else -> Long.MAX_VALUE
        }
        if (next > i) checkSpace(0)
        writeAudio(t, audioEnd, until, skip = false, data)
        lock.withLock {
            t.video = next
            if (t.kind == VideoKind.RECORDING && t.isCurrent()) totals.partBytes = part.bytes
        }
        if (turned) {
            shut(t, part, until)
        } else if (finished) {
            if (checkNotNull(cut).kind != CutKind.RESUME) shut(t, part, cut.timeUs)
            apply(t, cut)
        }
    }

    /**
     * Acrescenta o som até [until] e grava junto com o vídeo de [data]. [skip]: fora de trecho aberto, onde o
     * som sem lugar pode ainda ser do próximo trecho.
     */
    private fun writeAudio(t: Take, end: Long, until: Long, skip: Boolean, data: Regions = Regions(videoView)) {
        val part = t.part
        val sound = Regions(audioView)
        var a = t.audio
        if (part != null && !part.hasAudio && a < end) {
            val format = audio.format(end - 1)
            part.setAudio(lock.withLock { audioFormats[format] }, format)
        }
        while (a < end) {
            val time = audio.time(a)
            val belongs = part != null && (!skip || time < part.endUs)
            if (time >= until && !(skip && belongs)) break
            if (belongs && checkNotNull(part).addAudio(time, audio.size(a), audio.format(a))) sound.add(audio.offset(a), audio.size(a))
            a++
        }
        if (part != null && (data.isNotEmpty() || sound.isNotEmpty())) {
            part.flush(data.buffers() + sound.buffers(), if (a > t.audio) audio.time(a - 1) else video.time(t.video))
        }
        lock.withLock { t.audio = a }
    }

    /** Fecha o trecho aberto. */
    private fun shut(t: Take, part: OutputPart, untilUs: Long) {
        part.close(untilUs)
        lock.withLock {
            t.mode = Mode.SEEK
            t.sinceUs = untilUs
            if (t.kind == VideoKind.RECORDING && t.isCurrent() && totals.openUs >= 0) {
                totals.closedUs += part.endUs - totals.openUs
                totals.openUs = -1
            }
        }
    }

    private fun apply(t: Take, cut: Cut) {
        lock.withLock {
            t.cuts.removeFirst()
            when (cut.kind) {
                CutKind.PAUSE -> t.paused = true
                CutKind.RESUME -> {
                    t.paused = false
                    t.fallback = true
                    t.sinceUs = cut.timeUs
                    t.deadlineUs = cut.timeUs + KEYFRAME_WAIT_US
                    if (t.isCurrent() && t.cuts.isEmpty()) totals.stoppedUs = -1
                }
                CutKind.END -> t.ending = true
            }
        }
        if (cut.kind == CutKind.END) wait(t)
    }

    /** O arquivo só falta receber o som atrasado. */
    private fun wait(t: Take) = lock.withLock {
        t.mode = Mode.TAIL
        t.deadlineUs = clock() + AUDIO_WAIT_US
    }

    private fun tail(t: Take, audioEnd: Long) {
        val part = t.part
        if (part != null) {
            writeAudio(t, audioEnd, part.endUs, skip = false)
            val video = part.publish()
            t.part = null
            done(t, part.bytes, video)
        }
        if (!t.ending) {
            lock.withLock { t.mode = Mode.SEEK }
            return
        }
        end(t, if (t.saved > 0) null else empty(t))
    }

    private fun empty(t: Take) =
        Notice(if (t.kind == VideoKind.RECORDING) NoticeCode.EMPTY_RECORDING else NoticeCode.REPLAY_EMPTY)

    private fun done(t: Take, bytes: Long, video: SavedVideo) {
        t.saved++
        if (t.kind == VideoKind.RECORDING) {
            lock.withLock {
                if (t.isCurrent()) {
                    totals.finishedBytes += bytes
                    totals.partBytes = 0
                }
            }
        }
        listener.onSaved(video)
    }

    private fun end(t: Take, problem: Notice?) {
        val lost = lock.withLock {
            takes.remove(t)
            if (recording === t) recording = null
            t.lost
        }
        val notice = problem ?: if (lost > 0) Notice(NoticeCode.FRAMES_LOST, lost.toString()) else null
        if (t.kind == VideoKind.RECORDING) listener.onRecordingEnded(notice) else listener.onReplayEnded(notice)
    }

    /** Fecha com o que já está no disco e avisa. O resto da saída continua. */
    private fun fail(t: Take, cause: Exception) {
        val part = t.part
        t.part = null
        if (part != null) {
            try {
                part.salvage()?.let { done(t, part.bytes, it) }
            } catch (e: Exception) {
                cause.addSuppressed(e)
                try {
                    part.abandon()
                } catch (e: IOException) {
                    cause.addSuppressed(e)
                }
            }
        }
        val detail = listOfNotNull(cause.message ?: cause.javaClass.simpleName, cause.suppressed.firstOrNull()?.message)
            .joinToString("; ")
        val problem = when {
            t.kind == VideoKind.REPLAY && cause is Stop && cause.code == NoticeCode.STOP_LOW_SPACE ->
                Notice(NoticeCode.REPLAY_LOW_SPACE)
            t.kind == VideoKind.REPLAY -> Notice(NoticeCode.REPLAY_FAILED, detail)
            cause is Stop -> Notice(cause.code, detail)
            else -> Notice(NoticeCode.STOP_WRITE_FAILED, detail)
        }
        if (t.kind == VideoKind.RECORDING) listener.onFailure(problem)
        end(t, problem)
    }

    private class Stop(val code: NoticeCode, detail: String = "") : Exception(detail)

    /** Pedaços do anel para uma escrita: vizinhos viram um só, então quase sempre são um ou dois. */
    private class Regions(private val memory: ByteBuffer) {
        private val found = ArrayList<ByteBuffer>(2)

        fun add(at: Int, size: Int) {
            val last = found.lastOrNull()
            if (last != null && last.limit() == at) {
                last.limit(at + size)
            } else {
                found += memory.duplicate().apply {
                    clear()
                    limit(at + size)
                    position(at)
                }
            }
        }

        fun isNotEmpty() = found.isNotEmpty()
        fun buffers(): List<ByteBuffer> = found
    }

    private companion object {
        fun slice(memory: ByteBuffer, at: Int, size: Int): ByteBuffer {
            val b = memory.duplicate()
            b.clear()
            b.limit(at + size)
            b.position(at)
            return b.slice()
        }

        /** AAC a 384 kbps, o dobro do que se espera. */
        const val AUDIO_BYTES_PER_SECOND = 48_000
        const val AUDIO_EXTRA_SECONDS = 10
        const val VIDEO_ENTRIES = 1 shl 14
        const val AUDIO_ENTRIES = 1 shl 13

        const val FRAGMENT_US = 2_500_000L

        /** Abaixo disto, um quadro-chave não fecha o fragmento: o arquivo teria índice demais. */
        const val MIN_FRAGMENT_US = 900_000L

        /** Quanto o som pode chegar atrás do vídeo. A mixagem segura 200 ms. */
        const val AUDIO_LATENCY_US = 2_000_000L
        const val AUDIO_WAIT_US = 1_000_000L
        const val SEEK_AUDIO_US = 5_000_000L
        const val AUDIO_FRAME_US = 21_334L

        const val KEYFRAME_WAIT_US = 500_000L
        const val EARLY_KEY_US = 4_000_000L
        const val CLOSE_LAG_US = 2_000_000L

        /** Espaço que sobra para o índice, para o resto do sistema e para o jogo. */
        const val MIN_FREE_BYTES = 200L shl 20
    }
}
