package lume.app.ui

import android.app.Application
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import lume.core.Event
import lume.core.Notice
import lume.core.NoticeCode
import lume.core.OutputStats
import lume.core.Quality
import lume.core.Rec
import lume.core.RecorderState
import lume.core.SavedVideo
import lume.core.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class, qualifiers = "pt-rBR-w411dp-h891dp-port-xhdpi")
class ClicksTest {
    @get:Rule val rule = createComposeRule()

    private val sent = mutableListOf<Any>()
    private var settings = Settings()
    private val actions = RecordActions(
        start = { record, replay -> sent += record to replay },
        send = { sent += it },
        change = { settings = it(settings) },
        dismiss = { sent += it.code },
        openPermissions = { sent += "permissões" },
    )

    private fun record(ui: RecordUi) = rule.setContent { LumeTheme { Shell(Tab.RECORD, {}) { RecordScreen(ui, actions) } } }
    private fun button(text: String) = rule.onNode(hasText(text) and hasClickAction() and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
    private fun mark(text: String) = rule.onNode(hasContentDescription(text) and hasClickAction())

    @Test fun `o icone grava e so replay nao grava`() {
        record(RecordUi(settings = Settings(replay = true)))
        mark("Gravar").performClick()
        button("Só replay").performClick()
        assertEquals(listOf(true to true, false to true), sent)
    }

    @Test fun `gravando com replay`() {
        record(RecordUi(RecorderState.Active(Rec.RECORDING, replay = true), OutputStats(recordedUs = 61_000_000), replaySeconds = 45))
        button("Pausar").performClick()
        button("Salvar últimos 45 s").performClick()
        mark("Parar gravação").performClick()
        button("Encerrar sessão").performScrollTo().performClick()
        assertEquals(listOf(Event.Pause, Event.SaveReplay, Event.StopRecording, Event.End), sent)
        rule.onNodeWithContentDescription("Tempo gravado: 1 minuto 1 segundo").assertIsDisplayed()
    }

    @Test fun `replay em salvamento nao aceita outro toque`() {
        record(RecordUi(RecorderState.Active(Rec.OFF, replay = true, savingReplay = true)))
        button("Salvando replay…").assertIsNotEnabled()
        mark("Gravar").performClick()
        assertEquals(listOf<Any>(Event.Record), sent)
    }

    @Test fun `mudanca de estado e anunciada`() {
        record(RecordUi(RecorderState.Active(Rec.PAUSED, replay = false)))
        rule.onNode(hasText("Pausado") and SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assertIsDisplayed()
        button("Continuar").performClick()
        assertEquals(listOf<Any>(Event.Resume), sent)
    }

    @Test fun `aviso que dura nao tem dispensar e o de permissao leva aos ajustes do Android`() {
        record(
            RecordUi(
                RecorderState.Active(Rec.RECORDING, replay = false),
                notices = listOf(Notice(NoticeCode.FRAMES_LOST, "3"), Notice(NoticeCode.GAME_AUDIO_UNAVAILABLE)), audioAllowed = false,
            ),
        )
        rule.onNodeWithText("O armazenamento não acompanhou. Faltam 3 quadros.").assertIsDisplayed()
        // Só um dos dois tem o botão; se fossem dois, a busca falharia.
        rule.onNodeWithContentDescription("Dispensar aviso").performClick()
        button("Permitir").performClick()
        assertEquals(listOf<Any>(NoticeCode.FRAMES_LOST, "permissões"), sent)
    }

    @Test fun `ajustes rapidos`() {
        record(RecordUi(megabytesPerMinute = 75))
        rule.onNodeWithText("≈ 75 MB/min").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Equilíbrio").assertIsSelected()
        rule.onNodeWithText("Melhor").performScrollTo().performClick()
        rule.onNodeWithText("Microfone").performScrollTo().performClick()
        rule.onNodeWithText("Replay instantâneo").performScrollTo().performClick()
        assertEquals(Settings(quality = Quality.BEST, mic = true, replay = true), settings)
    }

    @Test fun `todo alvo de toque tem 48dp`() {
        record(RecordUi(settings = Settings(replay = true), notices = listOf(Notice(NoticeCode.REPLAY_SAVED))))
        val all = rule.onAllNodes(hasClickAction())
        val count = all.fetchSemanticsNodes().size
        assertTrue(count > 12)
        for (i in 0 until count) all[i].assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
    }

    @Test fun `excluir pede confirmacao`() {
        val deleted = mutableListOf<SavedVideo>()
        rule.setContent { LumeTheme { RecordingsScreen(LibraryUi.Ready(sampleVideos), LibraryActions(delete = { deleted += it })) } }
        val options = hasContentDescription("Opções de Lume 2026-12-21 22-10-03")
        rule.onNode(options).performClick()
        rule.onNodeWithText("Excluir").performClick()
        rule.onNodeWithText("Cancelar").performClick()
        assertTrue(deleted.isEmpty())
        rule.onNode(options).performClick()
        rule.onNodeWithText("Excluir").performClick()
        rule.onNodeWithText("Excluir").performClick()
        assertEquals(listOf(sampleVideos[2]), deleted)
    }

    @Test fun `tocar no video assiste`() {
        val watched = mutableListOf<SavedVideo>()
        rule.setContent { LumeTheme { RecordingsScreen(LibraryUi.Ready(sampleVideos), LibraryActions(watch = { watched += it })) } }
        rule.onNodeWithText("Lume 2026-12-22 14-30-12").performClick()
        assertEquals(listOf(sampleVideos[0]), watched)
    }

    @Test fun `codec so de hardware e barra acessivel`() {
        rule.setContent {
            LumeTheme {
                SettingsScreen(SettingsUi(Settings(mic = true), advanced = true, encoders = listOf(encoder(true, lume.core.Codec.HEVC), encoder(false, lume.core.Codec.AV1))), SettingsActions(change = actions.change))
            }
        }
        rule.onNode(hasText("HEVC") and hasClickAction()).performScrollTo().performClick()
        assertTrue(rule.onAllNodesWithText("AV1").fetchSemanticsNodes().isEmpty())
        rule.onNode(hasContentDescription("Volume do microfone")).performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(150f) }
        assertEquals(lume.core.Codec.HEVC to 150, settings.codec to settings.micVolume)
    }

    @Test fun `controles do video`() {
        val seeks = mutableListOf<Long>()
        rule.setContent {
            LumeTheme { PlayerScreen(PlayerUi("x", false, 5_000, 60_000), PlayerActions(toggle = { sent += "toca" }, seek = { seeks += it })) {} }
        }
        rule.onNodeWithContentDescription("Reproduzir").performClick()
        rule.onNode(hasContentDescription("Posição")).performSemanticsAction(SemanticsActions.SetProgress) { it(30_000f) }
        assertEquals(listOf<Any>("toca"), sent)
        assertEquals(listOf(30_000L), seeks)
    }

    private fun encoder(hardware: Boolean, codec: lume.core.Codec) = lume.core.EncoderCaps("x", codec, hardware, 1, 2, 2, true) { _, _, _ -> true }
}
