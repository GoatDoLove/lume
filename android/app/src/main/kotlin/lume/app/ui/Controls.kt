@file:OptIn(ExperimentalMaterial3Api::class)

package lume.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import lume.app.R
import lume.core.Notice

private val round = RoundedCornerShape(12.dp)

@Composable
fun LumeButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    danger: Boolean = false,
    enabled: Boolean = true,
    @DrawableRes icon: Int? = null,
) {
    val ink = when {
        primary -> Lume.night
        danger -> Lume.warm
        else -> Lume.snow
    }
    Row(
        modifier
            .heightIn(min = 48.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .clip(round)
            .background(if (primary) Lume.lavender else Lume.raised)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(painterResource(icon), null, Modifier.size(18.dp), tint = ink)
        Say(text, style = Lume.label, color = ink, align = TextAlign.Center)
    }
}

@Composable
fun LumeIconButton(@DrawableRes icon: Int, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        Alignment.Center,
    ) { Icon(painterResource(icon), null, Modifier.size(22.dp), tint = Lume.snow) }
}

/** Uma área de assunto único, com título. */
@Composable
fun Panel(modifier: Modifier = Modifier, title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Lume.panel).padding(20.dp),
        Arrangement.spacedBy(16.dp),
    ) {
        if (title != null) Say(title, Modifier.semantics { heading() }, Lume.heading)
        content()
    }
}

/** Rótulo, explicação e controle embaixo: cabe em qualquer largura e tamanho de letra. */
@Composable
fun Field(title: String, hint: String? = null, side: String? = null, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
        Column {
            // O valor desce de linha antes de espremer o título.
            FlowRow(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
                Say(title, Modifier.padding(end = 12.dp))
                if (side != null) Say(side, style = Lume.hint)
            }
            if (hint != null) Say(hint, style = Lume.hint)
        }
        content()
    }
}

@Composable
fun ToggleRow(title: String, on: Boolean, onChange: (Boolean) -> Unit, hint: String? = null) {
    val knob by animateFloatAsState(if (on) 1f else 0f, label = "chave")
    val track by animateColorAsState(if (on) Lume.lavender else Lume.line, label = "trilho")
    Row(
        Modifier
            .fillMaxWidth()
            // Canto pequeno: um maior comeria a perna de uma letra na última linha.
            .clip(RoundedCornerShape(6.dp))
            .toggleable(on, role = Role.Switch, onValueChange = onChange)
            .heightIn(min = 48.dp)
            .padding(vertical = 4.dp),
        Arrangement.spacedBy(16.dp),
        Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Say(title)
            if (hint != null) Say(hint, style = Lume.hint)
        }
        Box(
            Modifier.size(48.dp, 28.dp).drawBehind {
                drawRoundRect(track, cornerRadius = CornerRadius(size.height / 2))
                val r = size.height / 2 - 4.dp.toPx()
                val from = size.height / 2
                val x = from + (size.width - 2 * from) * if (layoutDirection == LayoutDirection.Rtl) 1 - knob else knob
                drawCircle(Lume.snow, r, Offset(x, size.height / 2))
            },
        )
    }
}

/**
 * Escolha única. Lado a lado enquanto todos os textos couberem inteiros; senão, um por linha, para
 * a letra grande não cortar palavra nenhuma.
 */
@Composable
fun <T> Segmented(label: String, options: List<Pair<T, String>>, current: T, onPick: (T) -> Unit) {
    Layout(
        content = {
            for ((value, text) in options) {
                val selected = value == current
                Box(
                    Modifier
                        .clip(round)
                        .selectable(selected, role = Role.RadioButton) { onPick(value) }
                        .padding(4.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (selected) Lume.line else Color.Transparent)
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    Alignment.Center,
                ) {
                    Say(
                        text,
                        style = Lume.label.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
                        color = if (selected) Lume.snow else Lume.lilac,
                        align = TextAlign.Center,
                    )
                }
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .clip(round)
            .background(Lume.night)
            .selectableGroup()
            .semantics { contentDescription = label },
    ) { cells, constraints ->
        val total = constraints.maxWidth
        val min = 48.dp.roundToPx()
        val natural = cells.map { it.maxIntrinsicWidth(Constraints.Infinity) }
        val equal = total / cells.size
        val widths = when {
            natural.all { it <= equal } -> List(cells.size) { equal }
            natural.sum() <= total -> natural.map { it + (total - natural.sum()) / cells.size }
            else -> null
        }
        if (widths != null) {
            val height = cells.indices.maxOf { cells[it].maxIntrinsicHeight(widths[it]) }.coerceAtLeast(min)
            val placed = cells.mapIndexed { i, cell -> cell.measure(Constraints.fixed(widths[i], height)) }
            layout(total, height) {
                var x = 0
                for (cell in placed) {
                    cell.placeRelative(x, 0)
                    x += cell.width
                }
            }
        } else {
            val placed = cells.map { it.measure(Constraints(total, total, min)) }
            layout(total, placed.sumOf { it.height }) {
                var y = 0
                for (cell in placed) {
                    cell.placeRelative(0, y)
                    y += cell.height
                }
            }
        }
    }
}

/** [spoken]: o valor por extenso, para o leitor de tela. */
@Composable
fun LumeSlider(
    label: String,
    spoken: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    steps: Int = 0,
    onDone: () -> Unit = {},
) {
    val state = remember(steps, range) { SliderState(value, steps, range) }
    state.value = value
    Slider(
        state = state,
        onValueChange = onChange,
        onValueChangeFinished = onDone,
        modifier = modifier.heightIn(min = 48.dp).semantics {
            contentDescription = label
            stateDescription = spoken
        },
        thumb = { Box(Modifier.size(22.dp).clip(CircleShape).background(Lume.snow)) },
        track = {
            val part = ((state.value - range.start) / (range.endInclusive - range.start)).coerceIn(0f, 1f)
            Box(
                Modifier.fillMaxWidth().heightIn(min = 6.dp).drawBehind {
                    val r = CornerRadius(size.height / 2)
                    drawRoundRect(Lume.line, cornerRadius = r)
                    val filled = Size(size.width * part, size.height)
                    val from = if (layoutDirection == LayoutDirection.Rtl) size.width - filled.width else 0f
                    drawRoundRect(Lume.lavender, Offset(from, 0f), filled, r)
                },
            )
        },
    )
}

/** Aviso com forma e texto próprios: a cor só reforça. */
@Composable
fun NoticeBar(notice: Notice, audioAllowed: Boolean, onDismiss: (() -> Unit)?, onAllow: () -> Unit) {
    val context = LocalContext.current
    NoticeBar(
        text = noticeText(context, notice, audioAllowed),
        tone = notice.code.tone(),
        detail = noticeDetail(notice).takeIf { audioAllowed },
        onAllow = onAllow.takeIf { !audioAllowed && notice.code.needsAudioPermission() },
        onDismiss = onDismiss,
    )
}

@Composable
fun NoticeBar(
    text: String,
    tone: NoticeTone,
    detail: String? = null,
    onAllow: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
) {
    val (icon, tint) = when (tone) {
        NoticeTone.GOOD -> R.drawable.ic_check to Lume.mint
        NoticeTone.WARNING -> R.drawable.ic_alert to Lume.warm
        NoticeTone.PROBLEM -> R.drawable.ic_alert to Lume.snow
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (tone == NoticeTone.PROBLEM) Lume.danger else Lume.raised)
            .heightIn(min = 48.dp)
            .padding(start = 16.dp, end = if (onDismiss == null) 16.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), null, Modifier.size(20.dp), tint = tint)
        Column(Modifier.weight(1f).padding(start = 12.dp, top = 12.dp, bottom = if (onAllow == null) 12.dp else 0.dp)) {
            Say(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, Lume.label.copy(fontWeight = FontWeight.Normal))
            if (detail != null) Say(detail, style = Lume.small, maxLines = 3)
            if (onAllow != null) LumeTextButton(stringResource(R.string.notice_allow), onAllow, Modifier.offset(x = (-12).dp))
        }
        if (onDismiss != null) LumeIconButton(R.drawable.ic_close, stringResource(R.string.notice_dismiss), onDismiss)
    }
}

/** Ação discreta, sem fundo. */
@Composable
fun LumeTextButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(round)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        Alignment.Center,
    ) { Say(text, style = Lume.label.copy(fontWeight = FontWeight.SemiBold), color = Lume.lavender, align = TextAlign.Center) }
}

/** Cartão de pergunta com botões que descem de linha quando a letra é grande. */
@Composable
fun Question(title: String, text: String, buttons: @Composable FlowRowScope.() -> Unit) {
    Column(
        Modifier
            .widthIn(max = 440.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(Lume.panel)
            .border(1.dp, Lume.line, RoundedCornerShape(24.dp))
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        Arrangement.spacedBy(12.dp),
    ) {
        Say(title, Modifier.semantics { heading() }, Lume.heading)
        Say(text, style = Lume.hint.copy(fontSize = Lume.label.fontSize))
        FlowRow(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            Arrangement.spacedBy(10.dp, Alignment.End), Arrangement.spacedBy(10.dp),
            content = buttons,
        )
    }
}
