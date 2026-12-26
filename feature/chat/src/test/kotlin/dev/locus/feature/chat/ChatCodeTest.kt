package dev.locus.feature.chat

import androidx.compose.ui.text.AnnotatedString
import dev.locus.core.markdown.code.CodeLanguage
import dev.locus.core.markdown.code.highlightCode
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatCodeTest {
    @Test fun aliasesMapToLanguages() {
        val cases = mapOf(
            CodeLanguage.JAVASCRIPT to listOf("js", "jsx", "mjs", "javascript", "JavaScript"),
            CodeLanguage.TYPESCRIPT to listOf("ts", "typescript"),
            CodeLanguage.TSX to listOf("tsx"),
            CodeLanguage.PYTHON to listOf("py", "python", "Python3"),
            CodeLanguage.SHELL to listOf("sh", "bash", "zsh", "shell"),
            CodeLanguage.CONSOLE to listOf("console", "shellsession"),
            CodeLanguage.KOTLIN to listOf("kt", "kts", "kotlin"),
            CodeLanguage.CPP to listOf("c++", "cc", "hpp", "cpp"),
            CodeLanguage.CSHARP to listOf("cs", "csharp"),
            CodeLanguage.RUBY to listOf("rb", "ruby"),
            CodeLanguage.GO to listOf("golang", "go"),
            CodeLanguage.RUST to listOf("rs", "rust"),
            CodeLanguage.JAVA to listOf("java"),
            CodeLanguage.SWIFT to listOf("swift"),
            CodeLanguage.JSON to listOf("json"),
            CodeLanguage.YAML to listOf("yaml", "yml"),
            CodeLanguage.HTML to listOf("html"),
            CodeLanguage.SQL to listOf("sql"),
            CodeLanguage.DIFF to listOf("diff", "patch"),
        )
        cases.forEach { (lang, aliases) -> aliases.forEach { assertEquals(lang, codeLanguageFor(it), it) } }
    }

    @Test fun fenceInfoAfterTheLanguageIsIgnored() {
        assertEquals(CodeLanguage.KOTLIN, codeLanguageFor("  kotlin title=\"Main.kt\""))
        assertEquals(CodeLanguage.PYTHON, codeLanguageFor("py{linenos}"))
    }

    @Test fun unsupportedOrMissingLanguagesArePlain() {
        listOf(null, "", "  ", "text", "default", "mermaid", "latex", "markdown").forEach {
            assertNull(codeLanguageFor(it), it.toString())
        }
    }

    @Test fun displayNames() {
        assertEquals("Code", languageDisplayName(testResources, null))
        assertEquals("JavaScript", languageDisplayName(testResources, "js"))
        assertEquals("C++", languageDisplayName(testResources, "cc"))
        assertEquals("bash", languageDisplayName(testResources, "bash"))
        assertEquals("zsh", languageDisplayName(testResources, "zsh"))
        assertEquals("Shell", languageDisplayName(testResources, "console"))
        assertEquals("XML", languageDisplayName(testResources, "xml"))
        assertEquals("scss", languageDisplayName(testResources, "scss"))
        assertEquals("Text", languageDisplayName(testResources, "text"))
        assertEquals("JSON", languageDisplayName(testResources, "json"))
        assertEquals("Mermaid", languageDisplayName(testResources, "Mermaid"))
        assertEquals("Mermaid", languageDisplayName(testResources, "mermaid"))
        assertEquals("LaTeX", languageDisplayName(testResources, "math"))
        assertEquals("LaTeX", languageDisplayName(testResources, "latex"))
        assertEquals("LaTeX", languageDisplayName(testResources, "tex"))
    }

    @Test fun highlightingKeepsTheTextAndAddsSpans() {
        val code = "fun main() { val s = \"hi\" } // done"
        val out = highlightCode(code, CodeLanguage.KOTLIN, dark = true)
        assertEquals(code, out.text)
        assertTrue(out.spanStyles.isNotEmpty())
        assertTrue(out.spanStyles.all { it.start in 0..code.length && it.end in 0..code.length })
    }

    /** The colours of [part] in [code], one for each character that isn't a space. */
    private fun coloursOf(part: String, code: AnnotatedString): Set<androidx.compose.ui.graphics.Color?> {
        val at = code.text.indexOf(part).also { check(it >= 0) { part } }
        return (at until at + part.length).filter { code.text[it] > ' ' }.map { i -> code.spanStyles.lastOrNull { i in it.start until it.end }?.item?.color }.toSet()
    }

    @Test fun aLinksHashIsPartOfItsString() {
        val code = """
            const NAV_LINKS = [
              { label: 'Features', href: '#features' },
              { label: 'Pricing', href: '#pricing' },
            ]
            <a href="#top" className="flex items-center gap-2">Top</a>
        """.trimIndent()
        listOf(true, false).forEach { dark ->
            val shown = ChatDiffHighlighter.highlight("src/App.jsx", code, dark)!!
            val string = coloursOf("'Features'", shown).single()
            listOf("'#features'", "'Pricing'", "'#pricing'", "\"#top\"", "\"flex items-center gap-2\"").forEach { assertEquals(setOf(string), coloursOf(it, shown), it) }
            assertTrue(string !in coloursOf("label", shown) + coloursOf("className", shown) + coloursOf("const", shown))
        }
    }

    @Test fun aTemplateLiteralIsAString() {
        val shown = ChatDiffHighlighter.highlight("a.js", "f('x', `on this line ${'$'}{n}`)", true)!!
        assertEquals(coloursOf("'x'", shown), coloursOf("`on this line", shown))
    }
}
