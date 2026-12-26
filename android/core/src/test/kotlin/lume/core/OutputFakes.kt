package lume.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** ffmpeg e ffprobe são só ferramentas de teste. Sem eles o teste falha: pular esconderia regressões. */
fun sh(vararg command: String): String {
    val err = File.createTempFile("lume", ".err")
    val p = ProcessBuilder(*command).redirectError(err).start()
    p.outputStream.close()
    val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
    check(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0) { "${command.joinToString(" ")}\n${err.readText()}" }
    val warnings = err.readText()
    err.delete()
    return out + warnings
}

private fun shBytes(vararg command: String): ByteArray {
    val p = ProcessBuilder(*command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    p.outputStream.close()
    return p.inputStream.readBytes().also { check(p.waitFor() == 0) { command.joinToString(" ") } }
}

val workDir: File by lazy { Files.createTempDirectory("lume-teste").toFile().also { d -> Runtime.getRuntime().addShutdownHook(Thread { d.deleteRecursively() }) } }

class Sample(val kind: TrackKind, val timeUs: Long, val key: Boolean, val data: ByteArray)

/**
 * Trechos codificados pelo ffmpeg, como o MediaCodec os entregaria: a cada segundo inteiro a tela pisca em
 * branco e toca um bipe, os dois por 100 ms, para medir o sincronismo do arquivo pronto.
 */
object Media {
    const val FPS = 60
    const val SECONDS = 8

    class Clip(val format: TrackFormat.Video, val samples: List<Sample>)

    private val clips = HashMap<String, Clip>()

    fun clip(codec: Codec, width: Int = 320, height: Int = 180): Clip = clips.getOrPut("$codec$width$height") {
        val raw = File(workDir, "$codec$width$height.bin")
        val source = "testsrc2=s=${width}x$height:r=$FPS:d=$SECONDS,eq=brightness=-0.4," +
            "drawbox=t=fill:color=white:enable='lt(mod(t+0.001,1),0.1)'"
        val encoder = when (codec) {
            Codec.H264 -> "-c:v libx264 -preset ultrafast -profile:v high -x264-params aud=1:scenecut=0 -f h264"
            Codec.HEVC -> "-c:v libx265 -preset ultrafast -x265-params aud=1:scenecut=0:repeat-headers=1:keyint=$FPS:min-keyint=$FPS:open-gop=0:bframes=0:log-level=none -f hevc"
            Codec.AV1 -> "-c:v libsvtav1 -preset 12 -svtav1-params pred-struct=1:keyint=$FPS:scd=0 -f ivf"
        }
        sh(*("ffmpeg -y -v error -f lavfi -i".split(" ") + source + "-pix_fmt yuv420p -g $FPS -bf 0".split(" ") + encoder.split(" ") + raw.path).toTypedArray())
        val bytes = raw.readBytes()
        val units = if (codec == Codec.AV1) ivf(bytes) else accessUnits(codec, bytes)
        check(units.size == SECONDS * FPS) { "$codec: ${units.size} quadros" }
        Clip(
            TrackFormat.Video(codec, width, height, FPS, config(codec, units[0])),
            units.mapIndexed { i, u -> Sample(TrackKind.VIDEO, i * 1_000_000L / FPS, i % FPS == 0, u) },
        )
    }

    /** O AudioSpecificConfig de AAC-LC, 48 kHz, estéreo. */
    val audioFormat = TrackFormat.Audio(48_000, 2, 128_000, byteArrayOf(0x11, 0x90.toByte()))

    val audio: List<Sample> by lazy {
        // Quadros de 48 amostras para o volume mudar com precisão de 1 ms.
        val tone = "sine=f=1000:r=48000:d=$SECONDS,asetnsamples=48,volume='if(lt(mod(t+0.0001,1),0.1),6,0)':eval=frame:precision=float"
        val adts = shBytes("ffmpeg", "-v", "error", "-f", "lavfi", "-i", tone, "-ac", "2", "-c:a", "aac", "-b:a", "128k", "-f", "adts", "-")
        val out = ArrayList<Sample>()
        var p = 0
        while (p < adts.size) {
            fun b(i: Int) = adts[p + i].toInt() and 0xff
            val n = (b(3) and 3 shl 11) or (b(4) shl 3) or (b(5) shr 5)
            // O encoder do ffmpeg atrasa 1024 amostras; o carimbo já desconta.
            out += Sample(TrackKind.AUDIO, (out.size - 1) * 1024 * 1_000_000L / 48_000, true, adts.copyOfRange(p + 7, p + n))
            p += n
        }
        out
    }

    private fun config(codec: Codec, first: ByteArray): ByteArray = if (codec == Codec.AV1) {
        checkNotNull(decoderConfig(codec, first))
    } else {
        val out = ByteArrayOutputStream()
        annexB(ByteBuffer.wrap(first)) { s, e ->
            val type = if (codec == Codec.HEVC) first[s].toInt() shr 1 and 63 else first[s].toInt() and 31
            if (type in if (codec == Codec.HEVC) 32..34 else 7..8) {
                out.write(byteArrayOf(0, 0, 0, 1))
                out.write(first, s, e - s)
            }
        }
        out.toByteArray()
    }

    /** Separa o fluxo pelos delimitadores que pedimos ao ffmpeg. */
    private fun accessUnits(codec: Codec, d: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArrayOutputStream>()
        annexB(ByteBuffer.wrap(d)) { s, e ->
            val starts = if (codec == Codec.HEVC) d[s].toInt() shr 1 and 63 == 35 else d[s].toInt() and 31 == 9
            if (starts) out += ByteArrayOutputStream()
            // Alterna os dois tamanhos de código de início.
            out.last().write(if (e % 2 == 0) byteArrayOf(0, 0, 1) else byteArrayOf(0, 0, 0, 1))
            out.last().write(d, s, e - s)
        }
        return out.map { it.toByteArray() }
    }

    private fun ivf(d: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val b = ByteBuffer.wrap(d).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var p = 32
        while (p < d.size) {
            val n = b.getInt(p)
            out += d.copyOfRange(p + 12, p + 12 + n)
            p += 12 + n
        }
        return out
    }
}

/** O que um leitor independente vê no arquivo. */
class Probe(val path: String) {
    private val streams = sh("ffprobe", "-v", "error", "-show_entries", "stream=codec_type,codec_name,codec_tag_string,width,height,nb_frames,duration,color_space", "-of", "compact=p=0", path)
        .lines().filter { it.isNotBlank() }.map { line -> line.split("|").associate { it.substringBefore("=") to it.substringAfter("=") } }
    val video = streams.first { it["codec_type"] == "video" }
    val audio = streams.firstOrNull { it["codec_type"] == "audio" }
    val seconds get() = video.getValue("duration").toDouble()
    val audioSeconds get() = audio?.getValue("duration")?.toDouble() ?: 0.0
    val frames get() = video.getValue("nb_frames").toInt()
    val audioFrames get() = audio?.getValue("nb_frames")?.toInt() ?: 0

    /** Decodifica tudo; qualquer aviso é falha. */
    fun decode() = apply {
        val said = sh("ffmpeg", "-v", "error", "-xerror", "-i", path, "-fps_mode", "passthrough", "-enc_time_base", "1:90000", "-f", "null", "-")
        check(said.isBlank()) { said }
    }

    /** Instantes, em segundos, em que começa um clarão inteiro. Os cortados por um comando não servem de medida. */
    fun flashes(): List<Double> {
        val times = sh("ffprobe", "-v", "error", "-select_streams", "v", "-show_entries", "packet=pts_time", "-of", "csv=p=0", path)
            .lines().filter { it.isNotBlank() }.map { it.trim(',').toDouble() }
        val gray = shBytes("ffmpeg", "-v", "error", "-i", path, "-map", "0:v", "-fps_mode", "passthrough", "-enc_time_base", "1:90000", "-vf", "scale=1:1:flags=area,format=gray", "-f", "rawvideo", "-")
        check(gray.size == times.size) { "${gray.size} quadros decodificados de ${times.size}" }
        val white = times.indices.map { times[it] to (gray[it].toInt() and 0xff > 200) }
        return rises(white).filter { t -> (white.firstOrNull { it.first > t && !it.second }?.first ?: 1e9) - t > 0.09 }
    }

    /** Instantes em que o bipe começa. */
    fun beeps(): List<Double> {
        val pcm = ByteBuffer.wrap(shBytes("ffmpeg", "-v", "error", "-i", path, "-map", "0:a", "-af", "aresample=async=1:first_pts=0", "-ac", "1", "-f", "s16be", "-"))
        val blocks = List(pcm.remaining() / 96) { b -> b / 1000.0 to (0 until 48).any { pcm.getShort(b * 96 + it * 2) > 3000 } }
        val rises = rises(blocks)
        // Um bipe só: exige 50 ms desde a subida anterior.
        return rises.filterIndexed { i, t -> i == 0 || t - rises[i - 1] > 0.05 }
    }

    private fun rises(levels: List<Pair<Double, Boolean>>) =
        levels.filterIndexed { i, (_, on) -> on && (i == 0 || !levels[i - 1].second) }.map { it.first }
}

/** Arquivo de verdade em uma pasta temporária, com defeitos por encomenda. */
class TestFile(val kind: VideoKind, private val owner: TestFiles, index: Int) : PendingVideo {
    val path = File(workDir, "${owner.name}-$index-$kind.mp4").toPath()
    private val channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.READ, StandardOpenOption.WRITE)
    var writes = 0
    var published = false
    var discarded = false
    override val size get() = channel.size()

    override fun write(position: Long, data: ByteBuffer) {
        writes++
        owner.beforeWrite(this, position, data.remaining())
        var at = position
        while (data.hasRemaining()) at += channel.write(data, at)
    }

    override fun read(position: Long, into: ByteBuffer) = channel.read(into, position)
    override fun truncate(size: Long) {
        channel.truncate(size)
    }
    override fun sync() = owner.onSync(this)
    override fun close() = channel.close()

    override fun publish(durationMs: Long, width: Int, height: Int): SavedVideo {
        owner.beforePublish(this)
        val bytes = size
        close()
        published = true
        return SavedVideo(path.toString(), path.fileName.toString(), kind, durationMs, bytes, width, height, 0)
    }

    override fun discard() {
        close()
        discarded = true
        Files.delete(path)
    }
}

class TestFiles(val name: String) : OutputFiles {
    val all = ArrayList<TestFile>()
    @Volatile var beforeWrite: (TestFile, Long, Int) -> Unit = { _, _, _ -> }
    @Volatile var beforePublish: (TestFile) -> Unit = {}
    @Volatile var onSync: (TestFile) -> Unit = {}
    @Volatile var onCreate: (VideoKind) -> Unit = {}
    @Volatile var free: () -> Long = { 1L shl 40 }
    override fun create(kind: VideoKind): PendingVideo {
        onCreate(kind)
        return TestFile(kind, this, all.size).also { all += it }
    }
    override fun freeBytes() = free()
}

/** Toca uma sessão: o relógio anda com as amostras, e o som chega 200 ms atrasado, como na mixagem real. */
class Session(name: String, replaySeconds: Int = 0, memory: Int = 16 shl 20) : OutputListener, AutoCloseable {
    val files = TestFiles(name)
    val saved = java.util.Collections.synchronizedList(ArrayList<SavedVideo>())
    val ended = java.util.concurrent.LinkedBlockingQueue<Pair<VideoKind, Notice?>>()
    val failures = java.util.Collections.synchronizedList(ArrayList<Notice>())
    @Volatile var keyframesAsked = 0
    @Volatile var now = START
    val output = RingOutput(files, this, ByteBuffer.allocateDirect(memory), replaySeconds) { now }
    private val events = ArrayList<Triple<Long, Int, () -> Unit>>()
    private val closed = AtomicBoolean()

    override fun onKeyframeNeeded() {
        keyframesAsked++
    }
    override fun onSaved(video: SavedVideo) {
        saved += video
    }
    override fun onRecordingEnded(problem: Notice?) {
        ended += VideoKind.RECORDING to problem
    }
    override fun onReplayEnded(problem: Notice?) {
        ended += VideoKind.REPLAY to problem
    }
    override fun onFailure(problem: Notice) {
        failures += problem
    }

    /** Agenda um comando para [second] da sessão. */
    fun at(second: Double, action: RingOutput.() -> Unit) = apply {
        events += Triple(START + (second * 1e6).toLong(), 0) { output.action() }
    }

    fun video(clip: Media.Clip, from: Double = 0.0, until: Double = 1e3, shift: Double = 0.0, latency: Double = 0.03) = apply {
        at(from + shift) { onFormat(clip.format) }
        play(clip.samples, from, until, shift, latency)
    }

    fun audio(from: Double = 0.0, until: Double = 1e3, shift: Double = 0.0) = apply {
        at(from + shift) { onFormat(Media.audioFormat) }
        play(Media.audio, from, until, shift, 0.2)
    }

    private fun play(samples: List<Sample>, from: Double, until: Double, shift: Double, latency: Double) {
        for (s in samples) {
            if (s.timeUs < from * 1e6 || s.timeUs >= until * 1e6) continue
            val time = START + s.timeUs + (shift * 1e6).toLong()
            // Como no MediaCodec: memória direta, e a amostra não começa na posição 0.
            val data = ByteBuffer.allocateDirect(s.data.size + 9).apply { position(5); put(s.data); limit(position()); position(5) }
            events += Triple(time + (latency * 1e6).toLong(), 1) {
                output.onSample(s.kind, data, time, s.key)
                check(data.position() == 5 && data.remaining() == s.data.size)
            }
        }
    }

    /** [pace]: quantas vezes mais rápido que o real; 0 não espera. */
    fun run(until: Double = 1e3, pace: Int = 0) = apply {
        val began = System.nanoTime()
        for ((time, _, action) in events.sortedWith(compareBy({ it.first }, { it.second }))) {
            if (time > START + until * 1e6) break
            now = maxOf(now, time)
            if (pace > 0) {
                val wait = (time - START) * 1000 / pace - (System.nanoTime() - began)
                if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait)
            }
            action()
        }
        events.clear()
    }

    fun end(second: Double) = apply {
        now = START + (second * 1e6).toLong()
        output.endRecording()
    }

    /** O fim de uma gravação ou replay; o que terminar antes fica guardado para a próxima chamada. */
    fun awaitEnd(kind: VideoKind = VideoKind.RECORDING): Notice? {
        val others = ArrayList<Pair<VideoKind, Notice?>>()
        repeat(500) {
            // Sem amostras o relógio da sessão continua andando.
            val end = ended.poll(20, TimeUnit.MILLISECONDS)
            if (end == null) {
                now += 100_000
                return@repeat
            }
            if (end.first == kind) return end.second.also { ended += others }
            others += end
        }
        error("não terminou")
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) output.close()
    }

    companion object {
        const val START = 50_000_000_000L
    }
}

/** Arquivo na memória que lembra cada escrita, para parar o mundo em qualquer byte. */
class LoggedFile(private var data: ByteArray = ByteArray(0)) : MediaFile {
    private val log = ArrayList<Pair<Long, ByteArray>>()
    private var used = data.size
    var written = 0L
    override val size get() = used.toLong()

    override fun write(position: Long, data: ByteBuffer) {
        val b = ByteArray(data.remaining())
        data.get(b)
        log += position to b
        written += b.size
        put(position, b, b.size)
    }

    private fun put(position: Long, b: ByteArray, n: Int) {
        val end = position.toInt() + n
        if (data.size < end) data = data.copyOf(end * 2)
        if (position > used) data.fill(0, used, position.toInt())
        b.copyInto(data, position.toInt(), 0, n)
        used = maxOf(used, end)
    }

    override fun read(position: Long, into: ByteBuffer): Int {
        if (position >= used) return -1
        val n = minOf(into.remaining(), used - position.toInt())
        into.put(data, position.toInt(), n)
        return n
    }

    override fun truncate(size: Long) {
        used = minOf(used, size.toInt())
    }

    override fun sync() {}
    override fun close() {}
    fun bytes() = data.copyOf(used)

    /** Como o arquivo estaria se tudo parasse depois de [bytes] bytes escritos. */
    fun stoppedAt(bytes: Long): LoggedFile {
        val f = LoggedFile(ByteArray(used))
        f.used = 0
        var left = bytes
        for ((at, b) in log) {
            if (left <= 0) break
            val n = minOf(left, b.size.toLong()).toInt()
            f.put(at, b, n)
            left -= n
        }
        return f
    }
}

fun failing(message: String): Nothing = throw IOException(message)
