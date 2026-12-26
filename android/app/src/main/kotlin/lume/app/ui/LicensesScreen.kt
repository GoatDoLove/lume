package lume.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import lume.app.R

@Composable
fun LicensesScreen(onBack: () -> Unit) {
    val resources = LocalResources.current
    fun read(id: Int) = paragraphs(resources.openRawResource(id).bufferedReader().use { it.readText() })
    val font = remember { read(R.raw.license_ofl) }
    val libraries = remember { read(R.raw.license_apache) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LumeIconButton(R.drawable.ic_back, stringResource(R.string.player_back), onBack)
                Say(stringResource(R.string.licenses), Modifier.padding(start = 4.dp).semantics { heading() }, Lume.title)
            }
        }
        item { Say(stringResource(R.string.licenses_font), Modifier.semantics { heading() }, Lume.heading) }
        items(font) { Say(it, style = Lume.hint) }
        item { Say(stringResource(R.string.licenses_libraries), Modifier.padding(top = 16.dp).semantics { heading() }, Lume.heading) }
        items(libraries) { Say(it, style = Lume.hint) }
    }
}

/**
 * As linhas do arquivo têm largura fixa e ficam serrilhadas em tela estreita: junta cada parágrafo,
 * tira as réguas de traços e mantém os títulos em maiúsculas na linha deles.
 */
fun paragraphs(license: String): List<String> = license.lines()
    .map { it.trim() }.filterNot { it.length > 4 && it.all { c -> c == '-' } }
    .joinToString("\n").split(Regex("\n{2,}"))
    .map { block -> block.lines().reduce { text, line -> text + (if (text.lines().last().let { it == it.uppercase() }) "\n" else " ") + line }.trim() }
    .filter { it.isNotEmpty() }
