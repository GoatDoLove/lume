package lume.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import lume.app.R

enum class Tab(val label: Int, val icon: Int) {
    RECORD(R.string.tab_record, R.drawable.ic_record),
    LIBRARY(R.string.tab_library, R.drawable.ic_library),
    SETTINGS(R.string.tab_settings, R.drawable.ic_settings),
}

@Composable
fun Page(content: @Composable () -> Unit) =
    Box(Modifier.fillMaxSize().background(Lume.night).safeDrawingPadding()) { content() }

/** Barra embaixo; com pouca altura (celular deitado) ela vai para o lado e devolve espaço à tela. */
@Composable
fun Shell(tab: Tab, onTab: (Tab) -> Unit, content: @Composable () -> Unit) {
    val insets = WindowInsets.safeDrawing
    BoxWithConstraints(Modifier.fillMaxSize().background(Lume.night)) {
        if (maxHeight < 480.dp && maxWidth > maxHeight) {
            Row(Modifier.fillMaxSize()) {
                Column(
                    Modifier.background(Lume.panel).windowInsetsPadding(insets.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical))
                        .width(88.dp).fillMaxHeight().selectableGroup(),
                    Arrangement.SpaceEvenly, Alignment.CenterHorizontally,
                ) { for (t in Tab.entries) TabItem(t, t == tab, Modifier.fillMaxWidth()) { onTab(t) } }
                Box(Modifier.weight(1f).windowInsetsPadding(insets.only(WindowInsetsSides.End + WindowInsetsSides.Vertical))) { content() }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).windowInsetsPadding(insets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) { content() }
                Row(
                    Modifier.fillMaxWidth().background(Lume.panel)
                        .windowInsetsPadding(insets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)).selectableGroup(),
                ) {
                    for (t in Tab.entries) TabItem(t, t == tab, Modifier.weight(1f)) { onTab(t) }
                }
            }
        }
    }
}

@Composable
private fun TabItem(tab: Tab, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .selectable(selected, role = Role.Tab, onClick = onClick)
            .heightIn(min = 64.dp)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        Arrangement.spacedBy(4.dp, Alignment.CenterVertically), Alignment.CenterHorizontally,
    ) {
        // O fundo atrás do ícone marca a aba também para quem não distingue as cores.
        Box(
            Modifier.clip(CircleShape).background(if (selected) Lume.line else Color.Transparent).padding(horizontal = 18.dp, vertical = 4.dp),
        ) { Icon(painterResource(tab.icon), null, Modifier.size(22.dp), tint = if (selected) Lume.lavender else Lume.lilac) }
        // Três nomes lado a lado não cabem com letra de 200% em 320dp: aqui ela cresce só até 150%.
        val density = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(1.5f))) {
            Say(
                stringResource(tab.label),
                style = Lume.small.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
                color = if (selected) Lume.snow else Lume.lilac, align = TextAlign.Center, maxLines = 1,
            )
        }
    }
}
