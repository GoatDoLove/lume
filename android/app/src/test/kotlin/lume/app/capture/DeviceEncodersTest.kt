package lume.app.capture

import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import androidx.test.ext.junit.runners.AndroidJUnit4
import lume.core.Codec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = android.app.Application::class)
class DeviceEncodersTest {
    private fun add(name: String, codec: Codec, encoder: Boolean = true, hardware: Boolean = true, color: Int = CodecCapabilities.COLOR_FormatSurface) {
        val profile = if (codec == Codec.H264) CodecProfileLevel.AVCProfileHigh else CodecProfileLevel.HEVCProfileMain
        val level = CodecProfileLevel().apply { this.profile = profile; level = CodecProfileLevel.AVCLevel51 }
        val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createVideoFormat(codec.mime, 1920, 1080))
            .setIsEncoder(encoder).setColorFormats(intArrayOf(color)).setProfileLevels(arrayOf(level)).build()
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder().setName(name).setIsEncoder(encoder)
                .setIsHardwareAccelerated(hardware).setIsSoftwareOnly(!hardware).setCapabilities(caps).build(),
        )
    }

    @Test fun `lista so encoders que aceitam a tela`() {
        add("c2.fab.avc.encoder", Codec.H264)
        add("c2.fab.hevc.encoder", Codec.HEVC)
        add("c2.fab.hevc.decoder", Codec.HEVC, encoder = false)
        add("c2.fab.hevc.memoria", Codec.HEVC, color = CodecCapabilities.COLOR_FormatYUV420Flexible)
        add("c2.android.avc.encoder", Codec.H264, hardware = false)
        assertEquals("consulta sozinho", CodecProfileLevel.AVCLevel51, DeviceEncoders.avcHighLevel("c2.fab.avc.encoder"))
        val found = DeviceEncoders.list().associateBy { it.name }
        assertEquals(setOf("c2.fab.avc.encoder", "c2.fab.hevc.encoder", "c2.android.avc.encoder"), found.keys)
        assertTrue(found.getValue("c2.fab.hevc.encoder").hardware && !found.getValue("c2.android.avc.encoder").hardware)
        assertEquals(Codec.HEVC, found.getValue("c2.fab.hevc.encoder").codec)
        assertEquals(0, DeviceEncoders.avcHighLevel("c2.fab.hevc.encoder"))
    }
}
