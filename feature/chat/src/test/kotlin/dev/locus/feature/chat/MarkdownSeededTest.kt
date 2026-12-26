package dev.locus.feature.chat

import dev.locus.core.markdown.PreparedMarkdown
import dev.locus.core.markdown.placeholderFor
import dev.locus.core.markdown.prepareMath
import dev.locus.core.testing.SeededRule
import dev.locus.core.testing.escaped
import dev.locus.core.testing.shorterLists
import org.junit.Test
import kotlin.random.Random

/**
 * A reply made ready for the screen ([prepareMath]) and for reading aloud ([SpeechText]), on random Markdown. Here and not in
 * `:core:markdown` because that module's tests can't see [SeededRule].
 */
class MarkdownSeededTest {
    private fun rule(cases: Int, size: Int) =
        SeededRule(cases = cases, shorter = ::shorterLists, show = { escaped(it.joinToString("")) }) { r: Random -> List(r.nextInt(1, size)) { r.piece() } }

    private fun Random.piece() = if (nextInt(12) == 0) Character.toString(ANY.random(this)) else PIECES.random(this)

    private fun PreparedMarkdown.withSources() = formulas.foldIndexed(markdown) { i, text, formula -> text.replace(placeholderFor(i, base).toString(), formula.source) }

    private fun problem(text: String): String? {
        val once = prepareMath(text)
        val twice = prepareMath(once.markdown)
        return when {
            // A formula's place is a character of the text's own the second time, so what stood around it may read differently.
            once.formulas.isEmpty() && (twice.markdown != once.markdown || twice.formulas.isNotEmpty()) -> "it became ${escaped(once.markdown)}, and then ${escaped(twice.markdown)}"
            once.formulas.indices.any { placeholderFor(it, once.base) !in once.markdown } -> "a formula has no place in ${escaped(once.markdown)}"
            // A formula on lines of its own becomes a fence; without one, putting the sources back gives the text again.
            "math\n" !in once.markdown && once.withSources() != text -> "with its formulas put back it is ${escaped(once.withSources())}"
            else -> null
        }
    }

    @Test
    fun `preparing a reply without formulas changes nothing more, and no text is lost`() = rule(40_000, 24).holds { problem(it.joinToString("")) }

    @Test
    fun `a formula after a code block is found, wherever the block stands`() = SeededRule(
        cases = 4_000,
        shorter = { (prefix, code) -> shorterLists(code).map { prefix to it } },
        show = { (prefix, code) -> escaped(block(prefix, code)) },
    ) { r: Random -> BEFORE.random(r) to List(r.nextInt(6)) { CODE.random(r) } }.holds { (prefix, code) ->
        val block = block(prefix, code)
        val prepared = prepareMath(block + "so \$x\$ holds")
        if (prepared.markdown == block + "so ${placeholderFor(0)} holds") null else "it became ${escaped(prepared.markdown)}"
    }

    /** A code block that opens after [prefix], its other lines indented as far, and a blank line. */
    private fun block(prefix: String, code: List<String>): String {
        val indent = prefix.map { if (it == '>') '>' else ' ' }.joinToString("")
        return "Text.\n\n$prefix```kotlin\n" + code.joinToString("") { "$indent$it\n" } + "$indent```\n\n"
    }

    @Test
    fun `a long reply is prepared to its end`() = rule(40, 24).holds { problem(it.joinToString("").repeat(LONG)) }

    @Test
    fun `any reply can be read aloud`() = rule(10_000, 24).holds { pieces ->
        val spoken = SpeechText.forAgentVoice(pieces.joinToString(""))
        if (spoken.text.isBlank()) "nothing is said" else null
    }

    private companion object {
        const val LONG = 300

        /** What a code block may open after on its line. */
        val BEFORE = listOf("", "  ", "> ", "- ", "* ", "1. ", "10) ", "  - ", "> - ", "- 1. ", "- > ")
        val CODE = listOf("val a = 1", "echo \$HOME", "\$a\$", "\\(b\\)", "$$", "`", "- item", "> quote", "", "~~~")
        val PIECES = listOf(
            "$", "$", "$$", "$$", "\\(", "\\)", "\\[", "\\]", "\\", "\\$", "`", "``", "```", "````", "~~~", "```math\n", "```kotlin\n", "\n", "\n", "\n\n", "\r\n", " ", " ", "  ", "\t",
            "> ", ">", "- ", "* ", "1. ", "10) ", "# ", "|", "|---|", "**", "_", "__", "~~", "[", "](", ")", "![", "<", "<think>", "</think>", "https://example.com/a_b",
            "x", "x^2", "a+b", "\\frac{1}{2}", "5", "10", "US", "and", "caf\u00E9", "\u6570\u5B66", "\uD83D\uDE00", "\u200D",
        )

        /** Any character but surrogates; private use ones are in it, which formulas' places must keep clear of. */
        val ANY = (1..Character.MAX_CODE_POINT).filter { Character.isDefined(it) && Character.getType(it).toByte() != Character.SURROGATE }
    }
}
