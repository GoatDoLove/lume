package lume.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import lume.app.R
import lume.core.Codec
import lume.core.EncoderCaps
import lume.core.Orientation
import lume.core.Resolution
import lume.core.Settings
import lume.core.VideoPlan

enum class TileState {
    /** O sistema sabe perguntar (Android 13+). */
    CAN_ASK,
    /** Só dá para explicar o caminho. */
    MANUAL,
    ADDED,
    NOT_ADDED,
}

data class SettingsUi(
    val settings: Settings = Settings(),
    val inSession: Boolean = false,
    val megabytesPerMinute: Int? = null,
    val advanced: Boolean = false,
    val encoders: List<EncoderCaps> = emptyList(),
    val plan: VideoPlan? = null,
    val tile: TileState = TileState.CAN_ASK,
    val version: String = "",
    /** O sistema sabe capturar um app só (Android 14+). */
    val canPickApp: Boolean = true,
)

data class SettingsActions(
    val change: ((Settings) -> Settings) -> Unit = {},
    val setAdvanced: (Boolean) -> Unit = {},
    val addTile: () -> Unit = {},
    val openLicenses: () -> Unit = {},
)

@Composable
fun SettingsScreen(ui: SettingsUi, actions: SettingsActions) {
    val s = ui.settings
    val change = actions.change
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 640.dp).padding(16.dp), Arrangement.spacedBy(16.dp)) {
            Say(stringResource(R.string.tab_settings), Modifier.padding(vertical = 8.dp).semantics { heading() }, Lume.title)
            if (ui.inSession) NoticeBar(stringResource(R.string.settings_next_session), NoticeTone.WARNING)

            Panel(title = stringResource(R.string.settings_video)) {
                QualityField(s, ui.megabytesPerMinute, change)
                Field(stringResource(R.string.resolution), stringResource(R.string.resolution_hint)) {
                    Segmented(
                        stringResource(R.string.resolution),
                        Resolution.entries.map { it to (it.shortSide?.let { p -> "${p}p" } ?: stringResource(R.string.resolution_native)) },
                        s.resolution,
                    ) { pick -> change { it.copy(resolution = pick) } }
                }
                Field(stringResource(R.string.fps), stringResource(R.string.fps_hint)) {
                    Segmented(stringResource(R.string.fps), listOf(30, 60).map { it to it.toString() }, s.fps) { pick ->
                        change { it.copy(fps = pick) }
                    }
                }
                if (ui.canPickApp) {
                    Field(stringResource(R.string.source), stringResource(if (s.oneApp) R.string.source_app_hint else R.string.source_screen_hint)) {
                        Segmented(
                            stringResource(R.string.source),
                            listOf(false to stringResource(R.string.source_screen), true to stringResource(R.string.source_app)),
                            s.oneApp,
                        ) { pick -> change { it.copy(oneApp = pick) } }
                    }
                }
                Field(
                    stringResource(R.string.orientation),
                    stringResource(if (s.orientation == Orientation.AUTO) R.string.orientation_auto_hint else R.string.orientation_fixed_hint),
                ) {
                    Segmented(
                        stringResource(R.string.orientation),
                        listOf(
                            Orientation.AUTO to stringResource(R.string.orientation_auto),
                            Orientation.LANDSCAPE to stringResource(R.string.orientation_landscape),
                            Orientation.PORTRAIT to stringResource(R.string.orientation_portrait),
                        ),
                        s.orientation,
                    ) { pick -> change { it.copy(orientation = pick) } }
                }
            }

            Panel(title = stringResource(R.string.settings_sound)) {
                ToggleRow(
                    stringResource(R.string.game_audio), s.gameAudio, { on -> change { it.copy(gameAudio = on) } },
                    stringResource(R.string.game_audio_hint),
                )
                ToggleRow(
                    stringResource(R.string.mic), s.mic, { on -> change { it.copy(mic = on) } }, stringResource(R.string.mic_hint),
                )
                if (s.mic) MicVolume(s.micVolume) { v -> change { it.copy(micVolume = v) } }
            }

            Panel(title = stringResource(R.string.settings_replay)) {
                ReplayFields(s, change)
                if (s.replay) Say(stringResource(R.string.replay_memory_hint), style = Lume.hint)
            }

            Panel(title = stringResource(R.string.settings_tile)) {
                Say(stringResource(R.string.tile_text), style = Lume.hint)
                when (ui.tile) {
                    TileState.CAN_ASK, TileState.NOT_ADDED -> LumeButton(stringResource(R.string.tile_add), actions.addTile)
                    TileState.MANUAL -> Say(stringResource(R.string.tile_manual))
                    TileState.ADDED -> Unit
                }
                if (ui.tile == TileState.ADDED || ui.tile == TileState.NOT_ADDED) {
                    Say(
                        stringResource(if (ui.tile == TileState.ADDED) R.string.tile_added else R.string.tile_not_added),
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }

            Panel(title = stringResource(R.string.settings_limits)) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (id in listOf(R.string.limit_protected, R.string.limit_game_audio, R.string.limit_voice_chat, R.string.limit_mic, R.string.limit_lock)) {
                        Bullet(stringResource(id))
                    }
                }
            }

            Panel {
                ToggleRow(
                    stringResource(R.string.settings_advanced), ui.advanced, actions.setAdvanced, stringResource(R.string.settings_advanced_hint),
                )
                if (ui.advanced) Advanced(ui, change)
            }

            Panel(title = stringResource(R.string.settings_about)) {
                Say(stringResource(R.string.about_offline), style = Lume.hint)
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    Say(stringResource(R.string.about_version, ui.version), Modifier.weight(1f), Lume.hint)
                    LumeButton(stringResource(R.string.licenses), actions.openLicenses)
                }
            }
        }
    }
}

@Composable
private fun Bullet(text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.padding(top = 7.dp).size(6.dp).clip(CircleShape).background(Lume.lavender))
        Say(text, Modifier.weight(1f), Lume.hint)
    }
}

@Composable
private fun MicVolume(volume: Int, onChange: (Int) -> Unit) {
    // Só grava ao soltar: arrastar não precisa escrever o arquivo dezenas de vezes.
    var value by remember(volume) { mutableFloatStateOf(volume.toFloat()) }
    val shown = stringResource(R.string.percent, value.roundToInt())
    Field(stringResource(R.string.mic_volume), side = shown) {
        LumeSlider(stringResource(R.string.mic_volume), shown, value, 0f..200f, { value = it }, steps = 19) { onChange(value.roundToInt()) }
    }
}

private val bitrates = listOf(2, 3, 4, 6, 8, 10, 12, 16, 20, 25, 30, 40, 50, 60, 80, 100)

@Composable
private fun Advanced(ui: SettingsUi, change: ((Settings) -> Settings) -> Unit) {
    val s = ui.settings
    val offered = Codec.entries.filter { codec -> codec == s.codec || ui.encoders.any { it.hardware && it.codec == codec } }
    Field(stringResource(R.string.codec), stringResource(R.string.codec_hint)) {
        Segmented(
            stringResource(R.string.codec),
            listOf<Pair<Codec?, String>>(null to stringResource(R.string.automatic)) + offered.map { it to stringResource(it.label()) },
            s.codec,
        ) { pick -> change { it.copy(codec = pick) } }
    }
    val automatic = (ui.plan?.bitrate ?: 16_000_000) / 1000
    val kbps = s.bitrateKbps
    Field(
        stringResource(R.string.bitrate), stringResource(R.string.bitrate_hint),
        side = kbps?.let { stringResource(R.string.bitrate_value, (it / 1000f).roundToInt()) },
    ) {
        Column {
            Segmented(
                stringResource(R.string.bitrate),
                listOf(false to stringResource(R.string.bitrate_automatic), true to stringResource(R.string.bitrate_custom)),
                kbps != null,
            ) { custom -> change { it.copy(bitrateKbps = if (custom) bitrates[nearest(automatic)] * 1000 else null) } }
            if (kbps != null) Bitrate(kbps) { v -> change { it.copy(bitrateKbps = v) } }
        }
    }
    Field(stringResource(R.string.plan)) {
        val plan = ui.plan
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (plan == null) {
                Say(stringResource(R.string.plan_none), style = Lume.hint)
            } else {
                Say(
                    stringResource(
                        R.string.plan_text, stringResource(plan.codec.label()), plan.width, plan.height, plan.fps,
                        (plan.bitrate / 1_000_000f).roundToInt().coerceAtLeast(1),
                    ),
                    style = Lume.label,
                )
                if (s.orientation == Orientation.AUTO) Say(stringResource(R.string.plan_rotates), style = Lume.hint)
                if (plan.reduced) Say(stringResource(R.string.plan_reduced), style = Lume.hint)
                if (!plan.hardware) Say(stringResource(R.string.plan_software), style = Lume.hint)
            }
        }
    }
    Field(stringResource(R.string.encoders)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (ui.encoders.isEmpty()) Say(stringResource(R.string.encoders_none), style = Lume.hint)
            for (e in ui.encoders) {
                Column {
                    Say(
                        stringResource(
                            R.string.encoder_line, stringResource(e.codec.label()),
                            stringResource(if (e.hardware) R.string.encoder_hardware else R.string.encoder_software),
                        ),
                        style = Lume.label,
                    )
                    Say(e.name, style = Lume.small)
                }
            }
        }
    }
}

private fun nearest(kbps: Int) = bitrates.indices.minBy { abs(bitrates[it] * 1000 - kbps) }

@Composable
private fun Bitrate(kbps: Int, onChange: (Int) -> Unit) {
    var index by remember(kbps) { mutableFloatStateOf(nearest(kbps).toFloat()) }
    val mbps = bitrates[index.roundToInt()]
    LumeSlider(
        stringResource(R.string.bitrate), stringResource(R.string.bitrate_value, mbps), index,
        0f..bitrates.lastIndex.toFloat(), { index = it }, steps = bitrates.size - 2,
    ) { onChange(mbps * 1000) }
}
