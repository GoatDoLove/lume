package lume.app.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log
import lume.core.AAC_FRAMES
import lume.core.AUDIO_RATE
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Transparente para AAC-LC estéreo na maior parte do material, e 1% de um vídeo de 16 Mbps. */
internal const val AAC_BITRATE = 160_000

/** Codifica blocos de [AAC_FRAMES] estéreo. Usado por uma thread só; qualquer chamada pode lançar. */
internal interface AudioEncoder {
    /** `false` se o encoder está sem espaço agora. */
    fun feed(pcm: ShortArray, ptsUs: Long): Boolean

    /** Entrega o que estiver pronto, esperando no máximo [waitUs] pelo primeiro. `true` depois do fim. */
    fun drain(waitUs: Long, output: Output): Boolean

    /** Avisa que acabou a entrada. `false` se o encoder está sem espaço agora. */
    fun end(): Boolean
    fun release()

    interface Output {
        /** Antes do primeiro quadro. [delay]: quadros de áudio que o encoder põe antes do conteúdo. */
        fun onConfig(config: ByteArray, delay: Int)
        fun onFrame(data: ByteBuffer)
    }
}

internal class AacEncoder : AudioEncoder {
    private val codec: MediaCodec = create()
    private val info = MediaCodec.BufferInfo()
    private var configured = false

    init {
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_RATE, 2)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, CodecProfileLevel.AACObjectLC)
            format.setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, INPUT_BYTES)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    override fun feed(pcm: ShortArray, ptsUs: Long): Boolean {
        val index = codec.dequeueInputBuffer(0)
        if (index < 0) return false
        val buffer = codec.getInputBuffer(index) ?: error("entrada $index sem buffer")
        check(buffer.capacity() >= INPUT_BYTES) { "entrada de ${buffer.capacity()} bytes" }
        buffer.clear()
        buffer.order(ByteOrder.nativeOrder())
        for (v in pcm) buffer.putShort(v)
        codec.queueInputBuffer(index, 0, INPUT_BYTES, ptsUs, 0)
        return true
    }

    override fun end(): Boolean {
        val index = codec.dequeueInputBuffer(0)
        if (index < 0) return false
        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        return true
    }

    override fun drain(waitUs: Long, output: AudioEncoder.Output): Boolean {
        var wait = waitUs
        while (true) {
            val index = codec.dequeueOutputBuffer(info, wait)
            wait = 0
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return false
            if (index < 0) continue // Formato ou buffers novos: lidos no primeiro quadro.
            try {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    if (!configured) {
                        configured = true
                        configure(output)
                    }
                    val data = codec.getOutputBuffer(index) ?: error("saída $index sem buffer")
                    data.position(info.offset).limit(info.offset + info.size)
                    output.onFrame(data)
                }
            } finally {
                codec.releaseOutputBuffer(index, false)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
        }
    }

    private fun configure(output: AudioEncoder.Output) {
        val format = codec.outputFormat
        val config = format.getByteBuffer("csd-0")?.let { ByteArray(it.remaining()).also(it.duplicate()::get) } ?: LC_48K_STEREO
        val declared = if (format.containsKey(ENCODER_DELAY)) format.getInteger(ENCODER_DELAY) else 0
        output.onConfig(config, if (declared in 1..MAX_DELAY) declared else FDK_DELAY)
    }

    override fun release() = codec.release()

    private companion object {
        const val INPUT_BYTES = AAC_FRAMES * 2 * 2
        const val ENCODER_DELAY = "encoder-delay"
        const val MAX_DELAY = 8192

        /** Encoder do Android (FDK): um bloco mais 576 de antecipação. Ele não declara o atraso no formato. */
        const val FDK_DELAY = 1600

        /** AudioSpecificConfig de AAC-LC, 48 kHz, 2 canais. */
        val LC_48K_STEREO = byteArrayOf(0x11, 0x90.toByte())

        /** O encoder do próprio Android primeiro: existe em quase todo aparelho e seu atraso é conhecido. */
        val ANDROID = listOf("c2.android.aac.encoder", "OMX.google.aac.encoder")

        fun create(): MediaCodec {
            val present = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.map { it.name }
            for (name in ANDROID) {
                if (name !in present) continue
                try {
                    return MediaCodec.createByCodecName(name)
                } catch (e: Exception) {
                    Log.w(TAG, "$name não abriu; tentando outro", e)
                }
            }
            return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        }
    }
}

internal const val TAG = "lume.audio"
