package lume.app.ui

import android.app.Application
import android.graphics.Path
import android.graphics.drawable.AdaptiveIconDrawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import lume.app.R
import lume.core.Codec
import lume.core.EncoderCaps
import lume.core.Notice
import lume.core.NoticeCode
import lume.core.OutputStats
import lume.core.Rec
import lume.core.RecorderState
import lume.core.SavedVideo
import lume.core.Settings
import lume.core.VideoKind
import lume.core.VideoPlan
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Fotografa cada tela em `build/telas`. As fotos são para olhar; o teste falha só se uma tela não desenhar. */
@OptIn(ExperimentalRoborazziApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class ScreenshotTest {
    private enum class Shape(val qualifiers: String, val font: Float = 1f) {
        PHONE("w411dp-h891dp-port-xhdpi"),
        SMALL("w320dp-h640dp-port-xhdpi", 2f),
        LAND("w891dp-h411dp-land-xhdpi"),
        TABLET("w800dp-h1280dp-port-mdpi"),
        LONG("w411dp-h2600dp-port-mdpi"),
    }

    private fun shot(name: String, vararg shapes: Shape = Shape.entries.minus(Shape.LONG).toTypedArray(), content: @Composable () -> Unit) {
        for (shape in shapes) for (language in listOf("pt-rBR", "en-rUS")) {
            if (language == "en-rUS" && shape != Shape.PHONE && shape != Shape.SMALL) continue
            RuntimeEnvironment.setQualifiers("$language-${shape.qualifiers}")
            RuntimeEnvironment.setFontScale(shape.font)
            val file = File("build/telas/$name-${shape.name.lowercase()}-${language.take(2)}.png")
            file.delete()
            captureRoboImage(file.path, RoborazziOptions(taskType = RoborazziTaskType.Record)) { LumeTheme(content) }
            assertTrue("$file não foi gravado", file.length() > 1_000)
        }
    }

    private fun record(name: String, ui: RecordUi) = shot(name) { Shell(Tab.RECORD, {}) { RecordScreen(ui, RecordActions()) } }

    private val live = OutputStats(recordedUs = 767_000_000, recordedBytes = 958_000_000, replayUs = 30_000_000)

    @Test fun `gravar ocioso`() = record("gravar-ocioso", RecordUi(settings = Settings(replay = true), megabytesPerMinute = 75))
    @Test fun `gravar primeira vez`() = record("gravar-primeira-vez", RecordUi(megabytesPerMinute = 75, audioAllowed = false))
    @Test fun gravando() =
        record("gravando", RecordUi(RecorderState.Active(Rec.RECORDING, replay = true), live, Settings(replay = true)))
    @Test fun `gravando sem replay`() =
        record("gravando-sem-replay", RecordUi(RecorderState.Active(Rec.RECORDING, replay = false), live.copy(recordedUs = 3_725_000_000)))
    @Test fun pausado() = record("pausado", RecordUi(RecorderState.Active(Rec.PAUSED, replay = false), live))
    @Test fun `so replay`() =
        record("so-replay", RecordUi(RecorderState.Active(Rec.OFF, replay = true), OutputStats(replayUs = 22_000_000), Settings(replay = true)))
    @Test fun iniciando() = record("iniciando", RecordUi(RecorderState.Starting(record = true, replay = false)))
    @Test fun `gravando com avisos`() = record(
        "gravar-aviso",
        RecordUi(
            RecorderState.Active(Rec.RECORDING, replay = false), live,
            notices = listOf(Notice(NoticeCode.VIDEO_REDUCED, "HEVC 1280×576, 30 fps"), Notice(NoticeCode.GAME_AUDIO_UNAVAILABLE)),
            audioAllowed = false,
        ),
    )
    @Test fun `ocioso depois de falha`() = record(
        "gravar-falha",
        RecordUi(notices = listOf(Notice(NoticeCode.RECORDING_SAVED), Notice(NoticeCode.STOP_WRITE_FAILED, "write failed: EIO (I/O error)")), megabytesPerMinute = 75),
    )

    private fun library(name: String, ui: LibraryUi, problem: String? = null) =
        shot(name) { Shell(Tab.LIBRARY, {}) { RecordingsScreen(ui, LibraryActions(), problem) { if (it.uri.endsWith("3")) null else scene(it.uri.last().code) } } }

    @Test fun gravacoes() = library("gravacoes", LibraryUi.Ready(sampleVideos))
    @Test fun `gravacoes vazia`() = library("gravacoes-vazia", LibraryUi.Ready(emptyList()))
    @Test fun `gravacoes com erro`() = library("gravacoes-erro", LibraryUi.Failed)
    @Test fun `gravacoes carregando`() = library("gravacoes-carregando", LibraryUi.Loading)

    private val encoders = listOf(
        EncoderCaps("c2.qti.hevc.encoder", Codec.HEVC, true, 100_000_000, 2, 2, true) { _, _, _ -> true },
        EncoderCaps("c2.qti.avc.encoder", Codec.H264, true, 100_000_000, 2, 2, true) { _, _, _ -> true },
        EncoderCaps("c2.android.avc.encoder", Codec.H264, false, 12_000_000, 2, 2, true) { _, _, _ -> true },
    )

    private fun settings(name: String, ui: SettingsUi, vararg shapes: Shape = arrayOf(Shape.PHONE, Shape.LAND, Shape.LONG, Shape.TABLET)) =
        shot(name, *shapes) { Shell(Tab.SETTINGS, {}) { SettingsScreen(ui, SettingsActions()) } }

    @Test fun ajustes() = settings("ajustes", SettingsUi(megabytesPerMinute = 75, version = "0.1.0"))
    @Test fun `ajustes avancado`() = settings(
        "ajustes-avancado",
        SettingsUi(
            Settings(mic = true, micVolume = 130, replay = true, codec = Codec.HEVC, bitrateKbps = 12_000), inSession = true, megabytesPerMinute = 90,
            advanced = true, encoders = encoders, plan = VideoPlan("c2.qti.hevc.encoder", Codec.HEVC, 1920, 864, 60, 12_000_000, true, true, false),
            tile = TileState.ADDED, version = "0.1.0",
        ),
    )
    @Test fun `ajustes com letra grande`() {
        RuntimeEnvironment.setQualifiers("pt-rBR-w320dp-h5200dp-port-mdpi")
        RuntimeEnvironment.setFontScale(2f)
        val file = File("build/telas/ajustes-avancado-letra-grande.png")
        captureRoboImage(file.path, RoborazziOptions(taskType = RoborazziTaskType.Record)) {
            LumeTheme {
                SettingsScreen(SettingsUi(Settings(mic = true, replay = true, bitrateKbps = 12_000), advanced = true, encoders = encoders), SettingsActions())
            }
        }
        assertTrue(file.length() > 1_000)
    }
    @Test fun licencas() = shot("licencas", Shape.PHONE) { Page { LicensesScreen {} } }

    @Test fun assistir() = shot("assistir", Shape.PHONE, Shape.LAND, Shape.SMALL) {
        PlayerScreen(PlayerUi("Lume 2026-12-22 14-30-12", true, 47_000, 767_000, 20f / 9), PlayerActions()) {
            Image(remembered, null, it)
        }
    }
    @Test fun `assistir com erro`() = shot("assistir-erro", Shape.PHONE) {
        PlayerScreen(PlayerUi("Lume 2026-12-22 14-30-12", failed = true), PlayerActions()) {}
    }
    @Test fun `pedido de microfone`() = shot("pedido-microfone", Shape.PHONE, Shape.SMALL) { AudioQuestion(false, {}, {}) }

    @Test fun `pergunta de excluir`() = shot("excluir", Shape.PHONE, Shape.SMALL) { Page { DeleteQuestion("Lume 2026-12-22 14-30-12.mp4", {}, {}) } }

    @Test fun icones() = shot("icones", Shape.PHONE) {
        val icon = LocalResources.current.getDrawable(R.mipmap.ic_launcher, null) as AdaptiveIconDrawable
        Row(Modifier.fillMaxSize().background(Color(0xFF446688)).padding(16.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
            Box(Modifier.size(96.dp).drawBehind {
                drawIntoCanvas {
                    val c = it.nativeCanvas
                    c.save()
                    c.clipPath(Path().apply { addCircle(size.width / 2, size.height / 2, size.width / 2, Path.Direction.CW) })
                    // As camadas têm 108dp para 72dp visíveis.
                    val out = (size.width * 0.25f).toInt()
                    for (layer in listOf(icon.background, icon.foreground)) {
                        layer.setBounds(-out, -out, size.width.toInt() + out, size.height.toInt() + out)
                        layer.draw(c)
                    }
                    c.restore()
                }
            })
            for (id in listOf(R.drawable.ic_stat_idle, R.drawable.ic_stat_recording, R.drawable.ic_stat_paused, R.drawable.ic_stat_replay)) {
                Icon(painterResource(id), null, Modifier.size(40.dp), tint = Color.White)
            }
        }
    }

    private val remembered = scene(3)

    /** Cena inventada, só para a foto ter o que mostrar. */
    private fun scene(seed: Int): ImageBitmap {
        val image = ImageBitmap(400, 180)
        val canvas = Canvas(image)
        val sky = listOf(Color(0xFF16324F), Color(0xFF3B1F4F), Color(0xFF1F4F3B), Color(0xFF4F331F))[seed % 4]
        canvas.drawRect(0f, 0f, 400f, 180f, Paint().apply { color = sky })
        canvas.drawCircle(Offset(300f - seed % 5 * 30, 50f), 24f, Paint().apply { color = Color(0xFFFFE3A8) })
        for (i in 0..5) canvas.drawRect(i * 80f - 20, 110f + (i * seed) % 4 * 12, i * 80f + 50, 180f, Paint().apply { color = Color(0xFF0B0F1A) })
        return image
    }
}

val sampleVideos = listOf(
    video(1, "Lume 2026-12-22 14-30-12", VideoKind.RECORDING, 767_000, 958_000_000),
    video(2, "Lume 2026-12-22 14-02-55 replay", VideoKind.REPLAY, 30_000, 37_400_000),
    video(3, "Lume 2026-12-21 22-10-03", VideoKind.RECORDING, 3_725_000, 4_650_000_000),
    video(4, "Lume 2026-12-20 19-45-31 replay", VideoKind.REPLAY, 15_000, 18_900_000),
)

private fun video(id: Int, name: String, kind: VideoKind, ms: Long, bytes: Long) =
    SavedVideo("content://media/external/video/media/$id", "$name.mp4", kind, ms, bytes, 1920, 864, taken(name))

private fun taken(name: String) =
    LocalDateTime.parse(name.substring(5, 24), DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm-ss")).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
