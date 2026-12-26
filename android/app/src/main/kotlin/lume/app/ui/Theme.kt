package lume.app.ui

import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import lume.app.R

/** Paleta da marca (brand/README.md), com as mesmas superfícies do app de PC. ContrastTest confere os pares de texto. */
object Lume {
    val night = Color(0xFF0F0B18)
    val panel = Color(0xFF171122)
    val raised = Color(0xFF241B36)
    val line = Color(0xFF3B2F56)
    val snow = Color(0xFFF6F2FF)
    val lilac = Color(0xFFB9AFD0)
    val lavender = Color(0xFFB49CFF)
    val violet = Color(0xFF7C5CFC)
    val ink = Color(0xFF15101F)
    val live = Color(0xFFFF5470)
    val warm = Color(0xFFFFC46B)
    val mint = Color(0xFF5CE0B8)
    val danger = Color(0xFF5A1A33)

    private val outfit = FontFamily(
        listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map {
            Font(R.font.outfit, it, variationSettings = FontVariation.Settings(FontVariation.weight(it.weight)))
        },
    )
    private val base = TextStyle(fontFamily = outfit, color = snow, lineHeight = 1.3.em)

    val clock = base.copy(fontSize = 52.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum", lineHeight = 1.1.em)
    val title = base.copy(fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
    val heading = base.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
    val body = base.copy(fontSize = 16.sp)
    val label = base.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium)
    val hint = base.copy(fontSize = 14.sp, color = lilac)
    val small = base.copy(fontSize = 12.sp, color = lilac)
}

@Composable
fun LumeTheme(content: @Composable () -> Unit) {
    val colors = darkColorScheme(
        primary = Lume.lavender, onPrimary = Lume.night, primaryContainer = Lume.line, onPrimaryContainer = Lume.snow,
        secondary = Lume.lavender, onSecondary = Lume.night, background = Lume.night, onBackground = Lume.snow,
        surface = Lume.panel, onSurface = Lume.snow, surfaceVariant = Lume.raised, onSurfaceVariant = Lume.lilac,
        surfaceContainer = Lume.raised, outline = Lume.line, error = Lume.live, onError = Lume.night,
    )
    MaterialTheme(colorScheme = colors) {
        CompositionLocalProvider(
            LocalTextSelectionColors provides TextSelectionColors(Lume.lavender, Lume.violet.copy(alpha = 0.4f)),
            content = content,
        )
    }
}

/** Texto do Lume: sempre com um dos estilos de [Lume]. */
@Composable
fun Say(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = Lume.body,
    color: Color = Color.Unspecified,
    align: TextAlign? = null,
    maxLines: Int = Int.MAX_VALUE,
) = Text(
    text, modifier, style = style, color = color.takeIf { it != Color.Unspecified } ?: style.color, textAlign = align,
    maxLines = maxLines, overflow = TextOverflow.Ellipsis,
)

/** Ícones claros nas barras do sistema: o Lume é escuro mesmo com o celular no tema claro. */
fun ComponentActivity.darkEdgeToEdge() {
    val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
    enableEdgeToEdge(bars, bars)
}
