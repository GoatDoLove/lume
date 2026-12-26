package lume.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import lume.app.R
import lume.core.Event
import lume.core.Notice
import lume.core.OutputStats
import lume.core.Quality
import lume.core.Rec
import lume.core.RecorderState
import lume.core.Settings

data class RecordActions(
    val start: (record: Boolean, replay: Boolean) -> Unit = { _, _ -> },
    val send: (Event) -> Unit = {},
    val change: ((Settings) -> Settings) -> Unit = {},
    val dismiss: (Notice) -> Unit = {},
    val openPermissions: () -> Unit = {},
)

/** O que a tela Gravar mostra. [replaySeconds]: os da sessão aberta, que podem diferir dos ajustes. */
data class RecordUi(
    val state: RecorderState = RecorderState.Idle,
    val stats: OutputStats = OutputStats(),
    val settings: Settings = Settings(),
    val replaySeconds: Int = settings.replaySeconds,
    val notices: List<Notice> = emptyList(),
    val megabytesPerMinute: Int? = null,
    val audioAllowed: Boolean = true,
    val notificationsAllowed: Boolean = true,
)

@Composable
fun RecordScreen(ui: RecordUi, actions: RecordActions) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Com altura de sobra, uma coluna só mesmo em tela larga deixaria os ajustes longe do botão.
        val wide = maxWidth >= 600.dp
        val height = maxHeight
        if (wide) {
            Row(Modifier.fillMaxSize(), Arrangement.spacedBy(24.dp)) {
                Column(
                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(24.dp).heightIn(min = height - 48.dp),
                    Arrangement.Center, Alignment.CenterHorizontally,
                ) { Hero(ui, actions, (height * 0.36f).coerceIn(112.dp, 200.dp)) }
                Column(
                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(vertical = 24.dp).padding(end = 24.dp)
                        .heightIn(min = height - 48.dp),
                    Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                ) {
                    Notices(ui, actions)
                    Details(ui, actions)
                }
            }
        } else {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Image(painterResource(R.drawable.logotype), stringResource(R.string.app_name), Modifier.padding(vertical = 16.dp).height(28.dp))
                // Acima do brilho do botão, que senão tingiria os avisos.
                Column(Modifier.widthIn(max = 520.dp).zIndex(1f), Arrangement.spacedBy(16.dp)) { Notices(ui, actions) }
                Spacer(Modifier.height(28.dp))
                Hero(ui, actions, (height * 0.22f).coerceIn(120.dp, 192.dp))
                Spacer(Modifier.height(28.dp))
                Column(Modifier.widthIn(max = 520.dp), Arrangement.spacedBy(16.dp)) { Details(ui, actions) }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun Notices(ui: RecordUi, actions: RecordActions) {
    if (!ui.notificationsAllowed && ui.settings.replay) {
        NoticeBar(stringResource(R.string.notice_notifications_off), NoticeTone.WARNING, onAllow = actions.openPermissions)
    }
    for (notice in ui.notices.asReversed()) {
        // Fora de uma sessão, uma situação que dura já não vale.
        if (notice.code.ongoing && ui.state == RecorderState.Idle) continue
        NoticeBar(notice, ui.audioAllowed, if (notice.code.ongoing) null else ({ actions.dismiss(notice) }), actions.openPermissions)
    }
}

@Composable
private fun Hero(ui: RecordUi, actions: RecordActions, mark: Dp) {
    val state = ui.state
    val active = state as? RecorderState.Active
    val rec = active?.rec
    val live = rec == Rec.RECORDING || rec == Rec.PAUSED
    val status = when (state) {
        RecorderState.Idle -> R.string.record_ready
        is RecorderState.Starting -> R.string.record_starting
        RecorderState.Stopping -> R.string.record_saving
        is RecorderState.Active -> when (state.rec) {
            Rec.OFF -> R.string.record_replay_on
            Rec.RECORDING -> R.string.record_recording
            Rec.PAUSED -> R.string.record_paused
            Rec.SAVING -> R.string.record_saving
        }
    }
    val start = { actions.start(true, ui.settings.replay) }
    RecordMark(
        look = when {
            rec == Rec.RECORDING -> MarkLook.RECORDING
            rec == Rec.PAUSED -> MarkLook.PAUSED
            active != null -> MarkLook.REPLAY
            else -> MarkLook.IDLE
        },
        size = mark,
        label = stringResource(if (live) R.string.record_stop_long else R.string.record_start),
        enabled = state == RecorderState.Idle || live || rec == Rec.OFF,
    ) {
        when {
            live -> actions.send(Event.StopRecording)
            rec == Rec.OFF -> actions.send(Event.Record)
            else -> start()
        }
    }
    Spacer(Modifier.height(24.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        val shape = when {
            rec == Rec.RECORDING -> R.drawable.ic_stat_recording to Lume.live
            rec == Rec.PAUSED -> R.drawable.ic_stat_paused to Lume.warm
            rec == Rec.OFF -> R.drawable.ic_stat_replay to Lume.mint
            else -> null
        }
        if (shape != null) Icon(painterResource(shape.first), null, Modifier.size(18.dp), tint = shape.second)
        Say(
            stringResource(status), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            if (live) Lume.heading else Lume.title, align = TextAlign.Center,
        )
    }
    val context = LocalContext.current
    if (live) {
        val ms = ui.stats.recordedUs / 1000
        val spoken = stringResource(R.string.record_elapsed, spokenTime(context, ms))
        Say(clock(ms), Modifier.semantics { contentDescription = spoken }, Lume.clock)
        Say(fileSize(context, ui.stats.recordedBytes), style = Lume.hint)
    } else if (rec == Rec.OFF) {
        val held = (ui.stats.replayUs / 1_000_000).toInt().coerceAtMost(ui.replaySeconds)
        Say(stringResource(R.string.record_replay_held, held), style = Lume.hint)
    }
    Spacer(Modifier.height(20.dp))
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (state == RecorderState.Idle) {
            LumeButton(stringResource(R.string.record_start), start, primary = true)
            if (ui.settings.replay) LumeButton(stringResource(R.string.record_replay_only), { actions.start(false, true) })
        }
        if (state is RecorderState.Starting) LumeButton(stringResource(R.string.record_cancel), { actions.send(Event.End) })
        if (live) {
            LumeButton(stringResource(R.string.record_stop), { actions.send(Event.StopRecording) }, primary = true)
            if (rec == Rec.PAUSED) LumeButton(stringResource(R.string.record_resume), { actions.send(Event.Resume) })
            else LumeButton(stringResource(R.string.record_pause), { actions.send(Event.Pause) })
        }
        if (rec == Rec.OFF) LumeButton(stringResource(R.string.record_start), { actions.send(Event.Record) }, primary = true)
        if (active?.replay == true) {
            LumeButton(
                if (active.savingReplay) stringResource(R.string.record_saving_replay)
                else stringResource(R.string.record_save_last, ui.replaySeconds),
                { actions.send(Event.SaveReplay) },
                enabled = !active.savingReplay,
            )
        }
    }
}

@Composable
private fun Details(ui: RecordUi, actions: RecordActions) {
    when (val state = ui.state) {
        RecorderState.Idle -> QuickSettings(ui, actions)
        is RecorderState.Active -> Panel {
            Say(stringResource(R.string.record_session_controls), style = Lume.hint)
            if (state.replay) {
                Say(stringResource(R.string.record_session_replay), style = Lume.hint)
                Box(Modifier.fillMaxWidth(), Alignment.Center) {
                    LumeButton(stringResource(R.string.record_end), { actions.send(Event.End) }, danger = true)
                }
            }
        }
        else -> Unit
    }
}

@Composable
private fun QuickSettings(ui: RecordUi, actions: RecordActions) {
    val s = ui.settings
    Panel {
        QualityField(s, ui.megabytesPerMinute, actions.change)
        ToggleRow(
            stringResource(R.string.game_audio), s.gameAudio, { on -> actions.change { it.copy(gameAudio = on) } },
            stringResource(R.string.game_audio_hint).takeIf { s.gameAudio && !ui.audioAllowed },
        )
        ToggleRow(stringResource(R.string.mic), s.mic, { on -> actions.change { it.copy(mic = on) } })
        ReplayFields(s, actions.change)
    }
    Say(
        stringResource(if (s.replay) R.string.record_consent_replay else R.string.record_consent),
        Modifier.fillMaxWidth().padding(horizontal = 12.dp), Lume.hint, align = TextAlign.Center,
    )
}

@Composable
fun QualityField(s: Settings, megabytesPerMinute: Int?, change: ((Settings) -> Settings) -> Unit) {
    Field(
        stringResource(R.string.quality),
        side = megabytesPerMinute?.let { stringResource(R.string.size_per_minute, it) },
    ) {
        Segmented(
            stringResource(R.string.quality),
            listOf(
                Quality.SMALL to stringResource(R.string.quality_small),
                Quality.BALANCED to stringResource(R.string.quality_balanced),
                Quality.BEST to stringResource(R.string.quality_best),
            ),
            s.quality,
        ) { pick -> change { it.copy(quality = pick) } }
    }
}

@Composable
fun ReplayFields(s: Settings, change: ((Settings) -> Settings) -> Unit) {
    ToggleRow(stringResource(R.string.replay), s.replay, { on -> change { it.copy(replay = on) } }, stringResource(R.string.replay_hint))
    if (s.replay) {
        Field(stringResource(R.string.replay_length)) {
            Segmented(
                stringResource(R.string.replay_length),
                listOf(15, 30, 45, 60).map { it to stringResource(R.string.seconds, it) },
                s.replaySeconds,
            ) { pick -> change { it.copy(replaySeconds = pick) } }
        }
    }
}
