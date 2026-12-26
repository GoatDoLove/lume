package lume.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class MarkLook { IDLE, RECORDING, PAUSED, REPLAY }

// Barras do ícone em 512 avos: centro, topo e base (brand/gerar.py).
private val bars = listOf(
    Triple(108f, 236f, 332f), Triple(182f, 164f, 372f), Triple(256f, 92f, 420f), Triple(330f, 196f, 388f), Triple(404f, 262f, 340f),
)

private fun DrawScope.bars(side: Color) {
    val u = size.width / 512
    bars.forEachIndexed { i, (x, top, bottom) ->
        drawRoundRect(
            if (i == 2) Color.White else side,
            Offset((x - 23) * u, top * u), Size(46 * u, (bottom - top) * u), CornerRadius(23 * u),
        )
    }
}

/**
 * O ícone do Lume é o botão de gravar. Só anima ao mudar de estado: um pulso contínuo faria o
 * aparelho compor e codificar quadros à toa durante a gravação.
 */
@Composable
fun RecordMark(look: MarkLook, size: Dp, label: String, enabled: Boolean, onClick: () -> Unit) {
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    val press by animateFloatAsState(if (pressed) 0.96f else 1f, label = "toque")
    val live by animateFloatAsState(if (look == MarkLook.IDLE) 0f else 1f, label = "ao vivo")
    val edge by animateColorAsState(
        when (look) {
            MarkLook.IDLE -> Lume.lavender
            MarkLook.RECORDING -> Lume.live
            MarkLook.PAUSED -> Lume.warm
            MarkLook.REPLAY -> Lume.mint
        },
        label = "borda",
    )
    val corner = RoundedCornerShape(24)
    Box(
        Modifier
            .drawBehind {
                val r = this.size.width * 1.15f
                drawCircle(Brush.radialGradient(0f to edge.copy(alpha = 0.26f), 1f to edge.copy(alpha = 0f), radius = r), r)
            }
            .size(size)
            .graphicsLayer {
                scaleX = press
                scaleY = press
            }
            .clip(corner)
            .clickable(touch, ripple(color = Color.White), enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .drawBehind {
                val round = CornerRadius(this.size.width * 0.24f)
                drawRoundRect(Brush.verticalGradient(listOf(Color(0xFFC2B0FF), Color(0xFF8460FA))), cornerRadius = round)
                scale(0.72f, 1f) {
                    drawCircle(
                        Brush.radialGradient(
                            0f to Color.White.copy(alpha = 0.6f), 1f to Color.White.copy(alpha = 0f),
                            center = Offset(center.x, this.size.height * 0.46f), radius = this.size.width * 0.41f,
                        ),
                        this.size.width,
                    )
                }
                drawRoundRect(Lume.raised, cornerRadius = round, alpha = live)
                bars(lerp(Lume.ink, Lume.lavender, live))
                if (live > 0f) {
                    val w = 3.dp.toPx()
                    drawRoundRect(
                        edge, Offset(w / 2, w / 2), Size(this.size.width - w, this.size.height - w),
                        CornerRadius(this.size.width * 0.24f - w / 2), Stroke(w), live,
                    )
                }
            },
    )
}
