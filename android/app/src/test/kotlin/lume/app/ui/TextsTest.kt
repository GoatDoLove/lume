package lume.app.ui

import androidx.compose.ui.graphics.Color
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** Frases e cores, sem Android. */
class TextsTest {
    /** nome → textos; em um plural, um por quantidade. */
    private fun strings(folder: String): Map<String, Map<String, String>> {
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/$folder/strings.xml")).documentElement
        val nodes = root.childNodes
        return (0 until nodes.length).map { nodes.item(it) }.filterIsInstance<Element>()
            .filter { it.getAttribute("translatable") != "false" }
            .associate { e ->
                val items = e.getElementsByTagName("item")
                e.getAttribute("name") to
                    if (e.tagName == "plurals") (0 until items.length).associate { (items.item(it) as Element).getAttribute("quantity") to items.item(it).textContent }
                    else mapOf("" to e.textContent)
            }
    }

    private fun formats(text: String) = Regex("%(\\d+\\$)?[a-z%]").findAll(text).map { it.value }.sorted().toList()

    @Test fun `toda frase tem tradução com os mesmos formatos`() {
        val english = strings("values")
        val portuguese = strings("values-pt")
        assertEquals("nomes diferentes entre os idiomas", english.keys, portuguese.keys)
        for ((name, texts) in english) {
            val expected = formats(texts.values.last())
            for (text in texts.values + portuguese.getValue(name).values) {
                assertTrue("$name está vazio", text.isNotBlank())
                assertEquals("formatos de $name: $text", expected, formats(text))
            }
            if (texts.size > 1) {
                assertEquals("quantidades de $name", setOf("one", "other"), texts.keys)
                assertEquals("quantidades de $name", setOf("one", "many", "other"), portuguese.getValue(name).keys)
            }
        }
    }

    @Test fun `nenhuma frase fixa no código`() {
        // Uma palavra de verdade passada direto a quem mostra texto.
        val shown = Regex("""(Say|LumeButton|LumeTextButton|setContentTitle|setContentText|contentDescription =|makeText)\(?\s*"[^"$]*\p{L}{3,}""")
        val found = File("src/main/kotlin/lume/app").walk().filter { it.extension == "kt" }
            .flatMap { file -> file.readLines().filter(shown::containsMatchIn).map { "${file.name}: ${it.trim()}" } }.toList()
        assertEquals(emptyList<String>(), found)
    }

    private fun luminance(c: Color): Double {
        fun channel(v: Float) = if (v <= 0.04045f) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        return 0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)
    }

    private fun contrast(a: Color, b: Color): Double {
        val (dark, light) = listOf(luminance(a), luminance(b)).sorted()
        return (light + 0.05) / (dark + 0.05)
    }

    @Test fun `texto tem contraste AA e desenho tem 3 para 1`() {
        val surfaces = listOf(Lume.night, Lume.panel, Lume.raised, Lume.line)
        val texts = surfaces.flatMap { back -> listOf(Lume.snow, Lume.lilac).map { it to back } } +
            listOf(Lume.night, Lume.panel, Lume.raised).flatMap { back -> listOf(Lume.lavender, Lume.warm).map { it to back } } +
            listOf(Lume.night to Lume.lavender, Lume.snow to Lume.danger, Lume.lilac to Lume.danger)
        for ((ink, back) in texts) assertTrue("texto $ink em $back: ${contrast(ink, back)}", contrast(ink, back) >= 4.5)
        val drawings = listOf(Lume.live to Lume.night, Lume.mint to Lume.night, Lume.warm to Lume.night, Lume.lavender to Lume.line, Lume.snow to Lume.line, Lume.mint to Lume.raised)
        for ((ink, back) in drawings) assertTrue("desenho $ink em $back: ${contrast(ink, back)}", contrast(ink, back) >= 3.0)
    }
}
