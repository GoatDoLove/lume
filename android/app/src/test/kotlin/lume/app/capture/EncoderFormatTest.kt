package lume.app.capture

import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import androidx.test.ext.junit.runners.AndroidJUnit4
import lume.core.Codec
import lume.core.VideoColor
import lume.core.VideoPlan
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.nio.ByteBuffer

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = android.app.Application::class)
class EncoderFormatTest {
    private fun plan(codec: Codec, w: Int = 1920, h: Int = 1080, fps: Int = 60, bitrate: Int = 15_000_000) =
        VideoPlan("e", codec, w, h, fps, bitrate, vbr = true, hardware = true, reduced = false)

    @Test fun `cada tentativa pede menos que a anterior`() {
        val formats = encoderFormats(plan(Codec.H264), 120f, CodecProfileLevel.AVCLevel52)
        assertEquals(3, formats.size)
        for ((more, less) in formats.zipWithNext()) assertTrue(more.keys.containsAll(less.keys) && more.keys.size > less.keys.size)
        assertEquals(CodecProfileLevel.AVCProfileHigh, formats[0].getInteger(MediaFormat.KEY_PROFILE))
        assertEquals(CodecProfileLevel.AVCLevel42, formats[0].getInteger(MediaFormat.KEY_LEVEL))
        for (format in formats) {
            assertEquals(1920, format.getInteger(MediaFormat.KEY_WIDTH))
            assertEquals(2, format.getInteger(MediaFormat.KEY_I_FRAME_INTERVAL))
            assertEquals(15_000_000, format.getInteger(MediaFormat.KEY_BIT_RATE))
        }
    }

    @Test fun `limite de fps so onde a tela passa dele, e perfil so se o encoder alcanca`() {
        fun ideal(codec: Codec, refresh: Float, level: Int) = encoderFormats(plan(codec), refresh, level).first()
        assertFalse(ideal(Codec.HEVC, 60.1f, 0).containsKey(MediaFormat.KEY_MAX_FPS_TO_ENCODER))
        assertEquals(60f, ideal(Codec.HEVC, 90f, 0).getFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER))
        assertFalse(ideal(Codec.HEVC, 60f, 0).containsKey(MediaFormat.KEY_PROFILE))
        assertFalse(ideal(Codec.H264, 60f, CodecProfileLevel.AVCLevel41).containsKey(MediaFormat.KEY_PROFILE))
    }

    @Test fun `nivel de h264 pela norma`() {
        assertEquals(CodecProfileLevel.AVCLevel31, avcLevel(plan(Codec.H264, 1280, 720, 30, 5_000_000)))
        assertEquals(CodecProfileLevel.AVCLevel4, avcLevel(plan(Codec.H264, 1920, 1080, 30, 10_000_000)))
        assertEquals(CodecProfileLevel.AVCLevel41, avcLevel(plan(Codec.H264, 1920, 1080, 30, 40_000_000)))
        assertEquals(CodecProfileLevel.AVCLevel51, avcLevel(plan(Codec.H264, 1080, 2400, 60, 15_000_000)))
        assertNull(avcLevel(plan(Codec.H264, 7680, 4320, 60)))
    }

    @Test fun `configuracao junta as partes e nao gasta o formato`() {
        val format = MediaFormat.createVideoFormat("video/avc", 16, 16).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(1, 2)))
            setByteBuffer("csd-1", ByteBuffer.wrap(byteArrayOf(3)))
        }
        repeat(2) { assertArrayEquals(byteArrayOf(1, 2, 3), codecConfig(format, Codec.H264)) }
        assertArrayEquals(byteArrayOf(1, 2), codecConfig(format, Codec.AV1))
        assertNull(codecConfig(MediaFormat(), Codec.HEVC))
    }

    @Test fun `cor e a que o encoder diz, menos no que mente`() {
        fun format(standard: Int?, range: Int? = null) = MediaFormat.createVideoFormat("video/avc", 2, 2).apply {
            standard?.let { setInteger(MediaFormat.KEY_COLOR_STANDARD, it) }
            range?.let { setInteger(MediaFormat.KEY_COLOR_RANGE, it) }
        }
        assertEquals(VideoColor.BT709, encoderColor(format(null), "c2.qti.avc.encoder"))
        assertEquals(VideoColor.BT601_625, encoderColor(format(MediaFormat.COLOR_STANDARD_BT601_PAL), "x"))
        assertEquals(VideoColor.BT709.copy(fullRange = true), encoderColor(format(MediaFormat.COLOR_STANDARD_BT709, MediaFormat.COLOR_RANGE_FULL), "x"))
        assertEquals(VideoColor.BT601_525, encoderColor(format(MediaFormat.COLOR_STANDARD_BT709), "OMX.google.h264.encoder"))
    }
}
