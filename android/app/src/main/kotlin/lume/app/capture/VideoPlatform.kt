package lume.app.capture

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.Surface
import lume.core.Codec
import lume.core.EncoderCaps
import lume.core.VideoColor
import lume.core.VideoPlan
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** O que o [VideoEngine] usa do Android. Separado para a troca de encoder ser testada sem aparelho. */
internal interface VideoPlatform {
    fun encoders(): List<EncoderCaps>

    /** Tamanho lógico da tela, já girado. */
    fun screenSize(): Size

    /** Configura e inicia. Lança se o encoder recusar. Os eventos chegam pelo [handler]. */
    fun openEncoder(plan: VideoPlan, handler: Handler, events: EncoderEvents): VideoEncoder

    /** Uma vez só por projeção: desde o Android 14 a segunda lança SecurityException. */
    fun createScreen(width: Int, height: Int, encoder: VideoEncoder, handler: Handler): VideoScreen

    /** Avisa quando a tela muda (`null`) ou quando o app capturado muda de tamanho. Fechar para de avisar. */
    fun watch(handler: Handler, changed: (content: Size?) -> Unit): AutoCloseable
}

internal interface EncoderEvents {
    /** SPS/PPS e afins, no formato de TrackFormat.Video.config. */
    fun onConfig(config: ByteArray, color: VideoColor)
    fun onOutput(index: Int, info: MediaCodec.BufferInfo)
    fun onError(error: Exception)
}

internal interface VideoEncoder {
    val surface: Surface
    fun buffer(index: Int): ByteBuffer
    fun release(index: Int)
    fun requestKeyframe()
    fun suspend(suspended: Boolean)
    fun signalEnd()

    /** Para e libera tudo, em qualquer estado. */
    fun close()
}

internal interface VideoScreen {
    fun switchTo(width: Int, height: Int, encoder: VideoEncoder)

    /** Deixa a tela virtual sem destino; [attach] a liga de novo. */
    fun detach()
    fun attach(encoder: VideoEncoder)
    fun release()
}

internal class AndroidVideoPlatform(
    private val context: Context,
    private val projection: MediaProjection,
) : VideoPlatform {
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val display: Display get() = displays.getDisplay(Display.DEFAULT_DISPLAY)

    override fun encoders() = DeviceEncoders.list()

    // WindowMetrics pede um contexto de janela, que um serviço não tem; aqui interessa mesmo a tela inteira.
    @Suppress("DEPRECATION")
    override fun screenSize(): Size = Point().also(display::getRealSize).let { Size(it.x, it.y) }

    override fun openEncoder(plan: VideoPlan, handler: Handler, events: EncoderEvents): VideoEncoder {
        val maxRefresh = display.supportedModes.maxOf { it.refreshRate }
        var refusal: Exception? = null
        for (format in encoderFormats(plan, maxRefresh, DeviceEncoders.avcHighLevel(plan.encoder))) {
            val codec = MediaCodec.createByCodecName(plan.encoder)
            try {
                return CodecEncoder(codec, format, plan.codec, handler, events)
            } catch (e: Exception) {
                codec.release()
                Log.w(TAG, "${plan.encoder} recusou $format", e)
                refusal = e
            }
        }
        throw refusal ?: IllegalStateException("sem formato para ${plan.encoder}")
    }

    override fun createScreen(width: Int, height: Int, encoder: VideoEncoder, handler: Handler): VideoScreen {
        val density = context.resources.displayMetrics.densityDpi
        val display = projection.createVirtualDisplay(
            "Lume", width, height, density, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            encoder.surface, object : VirtualDisplay.Callback() {}, handler,
        ) ?: error("o sistema não criou a tela virtual")
        return object : VideoScreen {
            override fun switchTo(width: Int, height: Int, encoder: VideoEncoder) {
                // Nesta ordem: ao mudar de tamanho, o Android 14+ calcula o desenho pela Surface do momento e não refaz
                // a conta quando ela troca. Com a antiga, a imagem sairia encolhida e cortada até o próximo giro.
                attach(encoder)
                display.resize(width, height, density)
            }

            override fun detach() {
                display.surface = null
            }

            override fun attach(encoder: VideoEncoder) {
                display.surface = encoder.surface
            }

            override fun release() = display.release()
        }
    }

    override fun watch(handler: Handler, changed: (Size?) -> Unit): AutoCloseable {
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) = Unit
            override fun onDisplayRemoved(id: Int) = Unit
            override fun onDisplayChanged(id: Int) {
                if (id == Display.DEFAULT_DISPLAY) changed(null)
            }
        }
        displays.registerDisplayListener(listener, handler)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return AutoCloseable { displays.unregisterDisplayListener(listener) }
        }
        val callback = object : MediaProjection.Callback() {
            override fun onCapturedContentResize(width: Int, height: Int) = changed(Size(width, height))
        }
        projection.registerCallback(callback, handler)
        return AutoCloseable {
            displays.unregisterDisplayListener(listener)
            projection.unregisterCallback(callback)
        }
    }
}

/** Assíncrono: os quadros prontos chegam por callback, sem laço de espera. */
private class CodecEncoder(
    private val codec: MediaCodec,
    format: MediaFormat,
    type: Codec,
    handler: Handler,
    events: EncoderEvents,
) : VideoEncoder {
    override val surface: Surface

    // Reaproveitados: setParameters lê na hora.
    private val keyframe = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }

    init {
        codec.setCallback(
            object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit
                override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) =
                    events.onOutput(index, info)
                override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) = events.onError(e)
                override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                    codecConfig(format, type)?.let { events.onConfig(it, encoderColor(format, codec.name)) }
                }
            },
            handler,
        )
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = codec.createInputSurface()
        try {
            codec.start()
        } catch (e: Exception) {
            surface.release()
            throw e
        }
    }

    override fun buffer(index: Int): ByteBuffer = codec.getOutputBuffer(index) ?: error("sem o buffer $index")
    override fun release(index: Int) = codec.releaseOutputBuffer(index, false)
    override fun requestKeyframe() = codec.setParameters(keyframe)
    override fun suspend(suspended: Boolean) =
        codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_SUSPEND, if (suspended) 1 else 0) })
    override fun signalEnd() = codec.signalEndOfInputStream()

    override fun close() {
        // release() sozinho basta, inclusive depois de erro, e não lança como stop().
        codec.release()
        surface.release()
    }
}

/** Pedimos BT.709, mas quem decide é o encoder. */
internal fun encoderColor(format: MediaFormat, encoder: String): VideoColor {
    // O encoder de software do Android 10 ignora o pedido, converte em BT.601 e ainda diz que é 709.
    if (encoder.startsWith("OMX.google.")) return VideoColor.BT601_525
    val color = when (format.getInteger(MediaFormat.KEY_COLOR_STANDARD, 0)) {
        MediaFormat.COLOR_STANDARD_BT601_PAL -> VideoColor.BT601_625
        MediaFormat.COLOR_STANDARD_BT601_NTSC -> VideoColor.BT601_525
        else -> VideoColor.BT709
    }
    return color.copy(fullRange = format.getInteger(MediaFormat.KEY_COLOR_RANGE, 0) == MediaFormat.COLOR_RANGE_FULL)
}

/** csd-0..2 emendados: em H.264 o SPS e o PPS vêm separados; em HEVC costumam vir juntos; em AV1 csd-0 já é o av1C. */
internal fun codecConfig(format: MediaFormat, codec: Codec): ByteArray? {
    val keys = if (codec == Codec.AV1) listOf("csd-0") else listOf("csd-0", "csd-1", "csd-2")
    val out = ByteArrayOutputStream()
    for (key in keys) {
        val part = format.getByteBuffer(key)?.duplicate() ?: continue
        out.write(ByteArray(part.remaining()).also(part::get))
    }
    return out.toByteArray().takeIf { it.isNotEmpty() }
}

/** Do formato ideal ao mínimo: chave opcional que um fabricante recusa não pode impedir a gravação. */
internal fun encoderFormats(plan: VideoPlan, maxRefresh: Float, avcHighLevel: Int): List<MediaFormat> {
    fun minimal() = MediaFormat.createVideoFormat(plan.codec.mime, plan.width, plan.height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, plan.bitrate)
        setInteger(MediaFormat.KEY_FRAME_RATE, plan.fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEYFRAME_SECONDS)
    }

    fun common() = minimal().apply {
        if (plan.vbr) setInteger(MediaFormat.KEY_BITRATE_MODE, EncoderCapabilities.BITRATE_MODE_VBR)
        // Tela parada não gera quadros; repetir o último mantém o vídeo andando e melhora a imagem.
        setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_AFTER_US)
        // Só onde a tela passa do pedido: com ritmos iguais, a menor variação faria perder quadros.
        if (maxRefresh > plan.fps + 1) setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, plan.fps.toFloat())
        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
    }

    val ideal = common().apply {
        setInteger(MediaFormat.KEY_PRIORITY, 0)
        // O ritmo real, e não o máximo: pedir mais sobe o clock do encoder e esquenta sem ganho.
        setInteger(MediaFormat.KEY_OPERATING_RATE, plan.fps)
        // Sem isto muitos encoders usam Baseline, que gasta mais bits pela mesma imagem.
        val level = if (plan.codec == Codec.H264) avcLevel(plan) else null
        if (level != null && level <= avcHighLevel) {
            setInteger(MediaFormat.KEY_PROFILE, CodecProfileLevel.AVCProfileHigh)
            setInteger(MediaFormat.KEY_LEVEL, level)
        }
    }
    return listOf(ideal, common(), minimal())
}

/** O menor nível de H.264 (tabela A-1 da norma; bitrate do perfil High) em que o plano cabe. */
internal fun avcLevel(plan: VideoPlan): Int? {
    val blocks = ((plan.width + 15) / 16) * ((plan.height + 15) / 16)
    return AVC_LEVELS.find { blocks <= it.blocks && blocks * plan.fps <= it.blocksPerSecond && plan.bitrate <= it.bitrate }?.level
}

private class AvcLevel(val level: Int, val blocks: Int, val blocksPerSecond: Int, val bitrate: Int)

private val AVC_LEVELS = listOf(
    AvcLevel(CodecProfileLevel.AVCLevel31, 3_600, 108_000, 17_500_000),
    AvcLevel(CodecProfileLevel.AVCLevel32, 5_120, 216_000, 25_000_000),
    AvcLevel(CodecProfileLevel.AVCLevel4, 8_192, 245_760, 25_000_000),
    AvcLevel(CodecProfileLevel.AVCLevel41, 8_192, 245_760, 62_500_000),
    AvcLevel(CodecProfileLevel.AVCLevel42, 8_704, 522_240, 62_500_000),
    AvcLevel(CodecProfileLevel.AVCLevel5, 22_080, 589_824, 168_750_000),
    AvcLevel(CodecProfileLevel.AVCLevel51, 36_864, 983_040, 300_000_000),
    AvcLevel(CodecProfileLevel.AVCLevel52, 36_864, 2_073_600, 300_000_000),
)

private const val TAG = "LumeVideo"
private const val KEYFRAME_SECONDS = 2
private const val REPEAT_AFTER_US = 100_000L
