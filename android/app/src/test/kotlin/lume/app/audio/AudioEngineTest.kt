package lume.app.audio

import android.Manifest
import android.media.MediaFormat
import android.media.projection.MediaProjection
import androidx.test.ext.junit.runners.AndroidJUnit4
import lume.core.NoticeCode
import lume.core.SampleSink
import lume.core.TrackFormat
import lume.core.TrackKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowMediaCodec
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** O motor com AudioRecord e MediaCodec do sistema sobre hardware de mentira (Robolectric). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = android.app.Application::class)
class AudioEngineTest {
    private val context = RuntimeEnvironment.getApplication()
    private val conditions: MutableList<Pair<NoticeCode, Boolean>> = Collections.synchronizedList(mutableListOf())
    private val opened = AtomicInteger()
    private val formats = Collections.synchronizedList(mutableListOf<TrackFormat>())
    private val pts = Collections.synchronizedList(mutableListOf<Long>())

    private val sink = object : SampleSink {
        override fun onFormat(format: TrackFormat) {
            formats += format
        }

        override fun onSample(kind: TrackKind, data: ByteBuffer, ptsUs: Long, keyframe: Boolean) {
            pts += ptsUs
        }
    }

    private fun engine(game: Boolean, mic: Boolean, volume: Int) =
        AudioEngine(context, Shadow.newInstanceOf(MediaProjection::class.java), game, mic, volume, sink) { code, on ->
            conditions += code to on
        }

    private fun allowMic() {
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        ShadowAudioRecord.setSourceProvider {
            opened.incrementAndGet()
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInShortArray(data: ShortArray, offset: Int, size: Int, blocking: Boolean): Int {
                    assertFalse("leitura bloqueante", blocking)
                    data.fill(7, offset, offset + 480)
                    return 480
                }
            }
        }
    }

    @After fun clean() {
        ShadowAudioRecord.clearSource()
        ShadowMediaCodec.clearCodecs()
    }

    @Test fun `fonte desligada ou com volume zero nao abre nada`() {
        allowMic()
        for (e in listOf(engine(false, false, 100), engine(false, true, 0))) {
            assertFalse(e.start())
            e.stop()
            e.stop()
        }
        assertEquals(0, opened.get())
        assertEquals(emptyList<Any>(), conditions)
    }

    @Test fun `sem permissao as duas fontes avisam`() {
        val e = engine(true, true, 100)
        assertFalse(e.start())
        e.stop()
        assertEquals(setOf(NoticeCode.MIC_UNAVAILABLE to true, NoticeCode.GAME_AUDIO_UNAVAILABLE to true), conditions.toSet())
    }

    @Test fun `parar sem ter comecado nao faz nada`() = engine(true, true, 100).stop()

    @Test fun `microfone vira faixa AAC continua`() {
        allowMic()
        ShadowMediaCodec.addEncoder(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            ShadowMediaCodec.CodecConfig(4096, 4096) { input, output -> output.put(input) },
        )
        val e = engine(false, true, 100)
        assertTrue(e.start())
        val giveUp = System.nanoTime() + 60_000_000_000L
        while (pts.size <= 25) {
            assertTrue("só ${pts.size} amostras: $conditions", System.nanoTime() < giveUp)
            Thread.sleep(5)
        }
        e.stop()
        val format = formats.single() as TrackFormat.Audio
        assertEquals(listOf(48_000, 2, 160_000), listOf(format.sampleRate, format.channels, format.bitrate))
        assertTrue(pts.zipWithNext().all { (a, b) -> b - a in 21_333L..21_334L })
        assertEquals(emptyList<Any>(), conditions)
    }
}
