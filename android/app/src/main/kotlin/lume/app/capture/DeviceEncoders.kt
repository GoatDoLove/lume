package lume.app.capture

import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaCodecList
import android.util.Log
import lume.core.Codec
import lume.core.EncoderCaps

/** Os encoders deste aparelho, inclusive os de software (EncoderCaps.hardware diz qual). Consulta MediaCodecList uma vez e guarda. */
object DeviceEncoders {
    private val encoders by lazy(::query)

    fun list(): List<EncoderCaps> = encoders

    /** Maior nível de H.264 High que o encoder declara, ou 0 sem High. */
    internal fun avcHighLevel(name: String): Int = encoders.let { highLevels[name] ?: 0 }

    private val highLevels = HashMap<String, Int>()

    private fun query(): List<EncoderCaps> = buildList {
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!info.isEncoder || info.isAlias) continue
            for (codec in Codec.entries) {
                val type = info.supportedTypes.find { it.equals(codec.mime, ignoreCase = true) } ?: continue
                try {
                    describe(info, codec, info.getCapabilitiesForType(type))?.let(::add)
                } catch (e: RuntimeException) {
                    // Declaração quebrada de fabricante: esse encoder fica de fora, os outros seguem.
                    Log.w(TAG, "${info.name} não descreve $type", e)
                }
            }
        }
    }

    private fun describe(info: MediaCodecInfo, codec: Codec, caps: CodecCapabilities): EncoderCaps? {
        val video = caps.videoCapabilities ?: return null
        val encoder = caps.encoderCapabilities ?: return null
        if (CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats) return null
        if (codec == Codec.H264) {
            highLevels[info.name] = caps.profileLevels
                .filter { it.profile == CodecProfileLevel.AVCProfileHigh }.maxOfOrNull { it.level } ?: 0
        }
        return EncoderCaps(
            name = info.name,
            codec = codec,
            hardware = info.isHardwareAccelerated,
            maxBitrate = video.bitrateRange.upper,
            widthAlignment = video.widthAlignment,
            heightAlignment = video.heightAlignment,
            vbr = encoder.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_VBR),
            // Os performance points só cobrem tamanhos padrão: um 2400×1080 a 60 ficaria de fora de um
            // encoder que declara FHD a 60 e o aguenta.
            supports = { width, height, fps -> video.areSizeAndRateSupported(width, height, fps.toDouble()) },
        )
    }

    private const val TAG = "LumeEncoders"
}
