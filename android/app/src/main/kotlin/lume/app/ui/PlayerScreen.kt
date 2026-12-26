package lume.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import lume.app.R

data class PlayerUi(
    val name: String,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    /** Largura ÷ altura; 0 enquanto não se sabe. */
    val aspect: Float = 0f,
    val failed: Boolean = false,
    /** Quanto os controles ficam sobre o vídeo; `null` não some nunca (leitor de tela ligado). */
    val hideAfterMs: Long? = 3_000,
)

data class PlayerActions(
    val toggle: () -> Unit = {},
    val seek: (Long) -> Unit = {},
    val back: () -> Unit = {},
    val share: () -> Unit = {},
    val openOther: () -> Unit = {},
)

@Composable
fun PlayerScreen(ui: PlayerUi, actions: PlayerActions, video: @Composable (Modifier) -> Unit) {
    var shown by remember { mutableStateOf(true) }
    var touches by remember { mutableIntStateOf(0) }
    LaunchedEffect(ui.playing, touches, ui.hideAfterMs) {
        if (ui.playing && ui.hideAfterMs != null) {
            delay(ui.hideAfterMs)
            shown = false
        } else {
            shown = true
        }
    }
    val controls = stringResource(R.string.player_show_controls)
    Box(
        Modifier.fillMaxSize().background(Color.Black).clickable(remember { MutableInteractionSource() }, null, onClickLabel = controls) {
            shown = !shown || ui.hideAfterMs == null
            touches++
        },
        Alignment.Center,
    ) {
        if (ui.failed) {
            Column(Modifier.widthIn(max = 420.dp).padding(32.dp), Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally) {
                Say(stringResource(R.string.player_failed), align = TextAlign.Center)
                LumeButton(stringResource(R.string.library_open_other), actions.openOther, primary = true)
            }
        } else {
            video(if (ui.aspect > 0) Modifier.aspectRatio(ui.aspect) else Modifier.fillMaxSize())
        }
        AnimatedVisibility(shown || ui.failed, Modifier.fillMaxSize(), fadeIn(), fadeOut()) {
            Box(Modifier.fillMaxSize()) {
                Row(
                    Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.8f), Color.Transparent)))
                        .safeDrawingPadding()
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LumeIconButton(R.drawable.ic_back, stringResource(R.string.player_back), actions.back)
                    Say(ui.name, Modifier.weight(1f).padding(horizontal = 4.dp), Lume.label, maxLines = 1)
                    LumeIconButton(R.drawable.ic_share, stringResource(R.string.library_share), actions.share)
                    LumeIconButton(R.drawable.ic_open, stringResource(R.string.library_open_other), actions.openOther)
                }
                if (!ui.failed) {
                    Timeline(ui, actions, Modifier.align(Alignment.BottomCenter)) { touches++ }
                }
            }
        }
    }
}

@Composable
private fun Timeline(ui: PlayerUi, actions: PlayerActions, modifier: Modifier, onTouch: () -> Unit) {
    val context = LocalContext.current
    var dragged by remember { mutableFloatStateOf(-1f) }
    val at = if (dragged >= 0) dragged.toLong() else ui.positionMs
    Column(
        modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f))))
            .safeDrawingPadding()
            .padding(start = 8.dp, end = 16.dp, top = 24.dp, bottom = 8.dp),
    ) {
        val of = stringResource(R.string.player_of, spokenTime(context, at), spokenTime(context, ui.durationMs))
        // Em linha própria: com letra grande, o tempo ao lado deixaria a barra sem espaço.
        Row(Modifier.fillMaxWidth().padding(start = 64.dp).clearAndSetSemantics { contentDescription = of }, Arrangement.SpaceBetween) {
            val style = Lume.small.copy(fontFeatureSettings = "tnum")
            Say(clock(at), style = style, color = Lume.snow)
            Say(clock(ui.durationMs), style = style)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            LumeIconButton(
                if (ui.playing) R.drawable.ic_pause else R.drawable.ic_play,
                stringResource(if (ui.playing) R.string.player_pause else R.string.player_play),
                actions.toggle,
            )
            LumeSlider(
                stringResource(R.string.player_position), of, at.toFloat().coerceIn(0f, ui.durationMs.coerceAtLeast(1).toFloat()),
                0f..ui.durationMs.coerceAtLeast(1).toFloat(),
                {
                    dragged = it
                    onTouch()
                },
            ) {
                if (dragged >= 0) actions.seek(dragged.toLong())
                dragged = -1f
            }
        }
    }
}
