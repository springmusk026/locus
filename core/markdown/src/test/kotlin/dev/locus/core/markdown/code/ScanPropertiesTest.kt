package dev.locus.core.markdown.code

import dev.locus.core.designsystem.CodeColors
import org.junit.Test
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What holds for any text in any language, tried on made-up texts full of quotes, brackets and comment marks. */
class ScanPropertiesTest {

    private val random = Random(20261226)

    private fun text(pieces: Int): String = buildString { repeat(random.nextInt(pieces)) { append(BITS.random(random)) } }

    private fun roles(code: String, language: CodeLanguage): List<CodeRole?> {
        val roles = arrayOfNulls<CodeRole>(code.length)
        val spans = scanCode(code, language)
        for (i in 0 until spans.size) roles.fill(spans.role(i), spans.start(i), spans.end(i))
        return roles.toList()
    }

    @Test
    fun `spans are in order, inside the text and apart, and the text is unchanged`() = repeat(TRIES) {
        val language = CodeLanguage.entries.random(random)
        val code = text(60)
        val spans = scanCode(code, language)
        var end = 0
        for (i in 0 until spans.size) {
            assertTrue(spans.start(i) >= end && spans.end(i) > spans.start(i), "$language: span $i in $code")
            end = spans.end(i)
        }
        assertTrue(end <= code.length)
        assertEquals(code, highlightCode(code, language, dark = random.nextBoolean()).text)
    }

    @Test
    fun `any beginning of a text can be scanned`() = CodeLanguage.entries.forEach { language ->
        val code = text(200)
        for (length in 0..code.length) scanCode(code.substring(0, length), language)
    }

    /** While a block is written, a finished line must not change colour with the lines after it. */
    @Test
    fun `a finished line keeps its colours whatever follows it`() = repeat(TRIES) {
        val language = CodeLanguage.entries.random(random)
        val before = text(25) + "\n"
        assertEquals(roles(before, language), roles(before + text(25), language).take(before.length), "$language: $before")
    }

    @Test
    fun `a line cut out has the colours it has in the whole`() = repeat(TRIES / 10) {
        val language = CodeLanguage.entries.random(random)
        val code = text(80)
        val spans = scanCode(code, language)
        val styles = codeStyles(CodeColors.of(dark = true))
        val roles = roles(code, language)
        var start = 0
        code.split('\n').forEach { line ->
            val shown = spans.styled(code, start, start + line.length, styles)
            assertEquals(line, shown.text)
            line.indices.forEach { i ->
                val styled = shown.spanStyles.singleOrNull { i in it.start until it.end }?.item
                assertEquals(roles[start + i]?.let { styles[it.ordinal] }, styled)
            }
            start += line.length + 1
        }
    }

    /** Counts reads instead of time: a text of the same thing over and over is what makes a careless scanner quadratic. */
    @Test
    fun `each character is read a few times at most, however long the text`() {
        val slow = ArrayList<String>()
        fun check(code: String, language: CodeLanguage, what: String) {
            val counted = Counted(code)
            scan(counted, language)
            if (counted.reads > code.length.toLong() * MOST_READS) slow += "$language, $what: ${counted.reads / code.length} reads a character"
        }
        for (language in CodeLanguage.entries) for (bit in BITS) check(bit.repeat(LONG / bit.length), language, bit)
        repeat(TRIES) {
            val few = List(1 + random.nextInt(4)) { BITS.random(random) }
            check(buildString { while (length < LONG / 2) append(few.random(random)) }, CodeLanguage.entries.random(random), few.toString())
        }
        assertEquals(emptyList(), slow)
    }

    private class Counted(private val text: String) : CharSequence {
        var reads = 0L
        override val length: Int get() = text.length
        override fun get(index: Int): Char = text[index].also { reads++ }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = text.substring(startIndex, endIndex).also { reads += it.length }
        override fun toString(): String = text
    }

    private companion object {
        const val TRIES = 5_000
        const val LONG = 4_000

        /** The worst text found takes 17; a quadratic one takes hundreds at this length. */
        const val MOST_READS = 40

        val BITS = listOf(
            "<", "<a ", "<a>", "</a>", "`\${", "\"", "'", "/", "/[", "/ a", "(", "{", "}", "<!--", "/*", "*/", "(*", "--[[", "[==", "[", "<<A\n", "<<A ", "<<<A\n",
            "#{", "\\", "r#", "R\"a", "R\"(", "%w(", "a: ", "a ", "- ", "=", "&a", "&", "<script>", "</script", "<style>", "s{", "s/", "y!", "q(", "@a", "url(", "\"\${",
            "\"\"\"", "f\"{", "\$(", "\$\"", "#", "# ", "//", "--", "\n", "=\n", "=begin\n", "\n=cut", ";", ",", "\n  ", "<?php ", "?>", "<%", "%>", "1", "1.", "'\\",
            "é", "\uD83D\uDE00", "\uD83D", "a:hover ", "#fff", "]]>", "<![CDATA[", "<T extends ", "-->", "\t", "x'", "@\"", "\n\"@", "#[", "#![", " = ", ">", "\r\n",
        )
    }
}
