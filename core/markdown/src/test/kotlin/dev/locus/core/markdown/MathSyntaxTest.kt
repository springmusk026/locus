package dev.locus.core.markdown

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MathSyntaxTest {

    private fun formulas(text: String) = prepareMath(text).formulas

    // Currency and other single dollars that are not maths.

    @Test
    fun `prices stay text`() {
        for (text in listOf(
            "It costs $5 and $10.",
            "Between $5-$10 a month.",
            "Pay bills \$100 and \$50",
            "From $1,000 to $2,000.",
            "US$5 and US$10",
            "Ca\$h and Ke\$ha",
            "It's $5, or $6 with tax.",
            "Just $5.",
            "set \$HOME and \$PATH",
            "costs $5 (or $10 with tax)",
        )) {
            val prepared = prepareMath(text)
            assertEquals(emptyList(), prepared.formulas, text)
            assertEquals(text, prepared.markdown, text)
        }
    }

    @Test
    fun `a price before a formula leaves the formula intact`() {
        val found = formulas("It costs $5.99 and the formula is \$x^2\$.")
        assertEquals(listOf("x^2"), found.map { it.latex })
    }

    @Test
    fun `escaped dollars are literal`() {
        assertEquals(emptyList(), formulas("Costs \\\$5 and \\\$x\\\$ too"))
        assertEquals(listOf("a \\\$ b"), formulas("\$a \\\$ b\$").map { it.latex })
    }

    // Inline maths.

    @Test
    fun `dollar inline maths`() {
        val prepared = prepareMath("Euler: \$e^{i\\pi} + 1 = 0\$, done.")
        assertEquals(listOf("e^{i\\pi} + 1 = 0"), prepared.formulas.map { it.latex })
        assertEquals("Euler: ${placeholderFor(0)}, done.", prepared.markdown)
        assertEquals("\$e^{i\\pi} + 1 = 0\$", prepared.formulas[0].source)
        assertEquals(false, prepared.formulas[0].display)
    }

    @Test
    fun `pandoc spacing rules for single dollars`() {
        assertEquals(emptyList(), formulas("a \$ x\$ b"))
        assertEquals(emptyList(), formulas("a \$x \$ b"))
        assertEquals(emptyList(), formulas("\$x\$5"))
        assertEquals(listOf("x"), formulas("\$x\$.").map { it.latex })
    }

    @Test
    fun `a formula may follow Chinese or Japanese directly`() {
        assertEquals(listOf("x^2"), formulas("其中\$x^2\$是变量").map { it.latex })
        assertEquals("其中${placeholderFor(0)}是变量", prepareMath("其中\$x\$是变量").markdown)
        assertEquals(listOf("a", "b"), formulas("设\$a\$和\$b\$为整数").map { it.latex })
        assertEquals(listOf("n"), formulas("ここで\$n\$は整数").map { it.latex })
        assertEquals(listOf("y"), formulas("データ\$y\$の").map { it.latex })
        assertEquals(listOf("速度"), formulas("其中\$速度\$是").map { it.latex })
    }

    @Test
    fun `prices and names in Chinese text, and dollars after other letters, stay text`() {
        for (text in listOf("价格\$5和\$10", "从\$5涨到\$10。", "售价US\$5，原价US\$6", "变量\$PATH和\$HOME", "变量 \$PATH和\$HOME", "é\$x\$", "я\$x\$", "한\$x\$")) {
            assertEquals(emptyList(), formulas(text), text)
            assertEquals(text, prepareMath(text).markdown)
        }
    }

    @Test
    fun `a unit may follow a formula in Chinese`() {
        assertEquals(listOf("5", "3"), formulas("边长为\$5\$cm，高为\$3\$cm").map { it.latex })
        assertEquals(listOf("r", "S"), formulas("半径为\$r\$cm，面积为\$S\$").map { it.latex })
        assertEquals(listOf("x^2", "e^-", "(a+b)"), formulas("设\$x^2\$m，\$e^-\$和\$(a+b)\$kg").map { it.latex })
        assertEquals(listOf("x=速度"), formulas("设 \$x=速度\$，则").map { it.latex })
    }

    @Test
    fun `what stands between two prices or names in unspaced text is no formula`() {
        for (text in listOf(
            "PHP中的\$_GET和\$_POST变量", "使用\${name}和\${age}拼接", "用\$(date)和\$(pwd)", "变量 \$_GET和\$_POST",
            "变量\$PATH：\$HOME", "变量\$PATH,\$HOME", "变量\$PATH.\$HOME", "变量\$HOME\$PATH",
            "苹果\$5（原价\$）", "苹果\$5(原价\$)", "| 价格\$5 | 价格\$ |", "苹果\$5（原价\$），其中",
            // A reply that is still being written.
            "价格是\$5，另一个是\$", "价格\$5和\$", "价格\$5，\$", "价格\$5,\$", "价格\$5/\$", "从\$5-\$", "从\$1,000 - \$",
        )) {
            assertEquals(emptyList(), formulas(text), text)
            assertEquals(text, prepareMath(text).markdown)
        }
    }

    @Test
    fun `a formula may follow an Arabic letter, prices and names stay text`() {
        assertEquals(listOf("a", "b"), formulas("حيث \$a\$ و\$b\$ عددان").map { it.latex })
        assertEquals(listOf("x^2"), formulas("قيمة\$x^2\$، ثم").map { it.latex })
        for (text in listOf(
            "السعر \$5 و\$10", "بسعر\$5 أو\$6", "بسعر\$5 أو\$", "بسعر\$5، و\$", "بسعر\$5،\$", "المتغير\$PATH و\$HOME", "المتغيرات و\$PATH و\$HOME",
            "٥\$x\$",
        )) {
            assertEquals(emptyList(), formulas(text), text)
            assertEquals(text, prepareMath(text).markdown)
        }
    }

    @Test
    fun `parenthesis delimiters`() {
        val prepared = prepareMath("""where \(a_1 * b_2\) holds""")
        assertEquals(listOf("a_1 * b_2"), prepared.formulas.map { it.latex })
        assertEquals("where ${placeholderFor(0)} holds", prepared.markdown)
    }

    @Test
    fun `maths keeps markdown characters away from the parser`() {
        val prepared = prepareMath("\$a_1 * b_2 * c_3\$ and *real emphasis*")
        assertEquals("${placeholderFor(0)} and *real emphasis*", prepared.markdown)
    }

    @Test
    fun `inline maths does not cross a blank line`() {
        assertEquals(emptyList(), formulas("\$a\n\nb\$"))
        assertEquals(listOf("a\nb"), formulas("\$a\nb\$").map { it.latex })
    }

    @Test
    fun `several formulas get their own placeholders`() {
        val prepared = prepareMath("\$a\$, \$b\$ and \\(c\\)")
        assertEquals(listOf("a", "b", "c"), prepared.formulas.map { it.latex })
        assertEquals("${placeholderFor(0)}, ${placeholderFor(1)} and ${placeholderFor(2)}", prepared.markdown)
        assertEquals("c", prepared.formulaAt(placeholderFor(2))?.latex)
        assertEquals(null, prepared.formulaAt('x'))
    }

    // Display maths.

    @Test
    fun `double dollars on their own lines become a math fence`() {
        val prepared = prepareMath("Before\n\n$$\n\\int_0^1 x\\,dx\n$$\n\nAfter")
        assertEquals("Before\n\n```math\n\\int_0^1 x\\,dx\n```\n\nAfter", prepared.markdown)
        assertEquals(emptyList(), prepared.formulas)
    }

    @Test
    fun `single line display maths becomes a fence`() {
        assertEquals("```math\nE = mc^2\n```\n", prepareMath("\$\$E = mc^2\$\$").markdown)
        assertEquals("Text\n```math\na+b\n```\nmore", prepareMath("Text\n\\[ a+b \\]\nmore").markdown)
    }

    @Test
    fun `display maths inside a sentence stays inline`() {
        val prepared = prepareMath("so \$\$x^2\$\$ is positive")
        assertEquals("so ${placeholderFor(0)} is positive", prepared.markdown)
        assertEquals(true, prepared.formulas.single().display)
    }

    @Test
    fun `display maths in a list item keeps the item's indentation`() {
        val prepared = prepareMath("1. First\n2. $$\n   a = b\n   $$\n3. Third")
        assertEquals("1. First\n2. ```math\n   a = b\n   ```\n3. Third", prepared.markdown)
    }

    @Test
    fun `display maths in a blockquote keeps the quote markers`() {
        val prepared = prepareMath("> $$\n> a = b\n> $$\n")
        assertEquals("> ```math\n> a = b\n> ```\n", prepared.markdown)
    }

    @Test
    fun `an unclosed display delimiter is left alone`() {
        val text = "$$ a = b\n\nno end"
        assertEquals(text, prepareMath(text).markdown)
    }

    // Code is never touched.

    @Test
    fun `code spans and fences are skipped`() {
        val text = "Run `echo \$HOME \$x\$` then\n\n```sh\nprice=\$5; echo \$x\$\n$$\n```\n\nand ``a \$b\$ c``"
        val prepared = prepareMath(text)
        assertEquals(text, prepared.markdown)
        assertEquals(emptyList(), prepared.formulas)
    }

    @Test
    fun `maths after a code fence is still found`() {
        val prepared = prepareMath("```\ncode \$x\$\n```\nThen \$y\$.")
        assertEquals(listOf("y"), prepared.formulas.map { it.latex })
    }

    /** #876: the block's closing line was taken for the start of another one, which hid every formula after it. */
    @Test
    fun `maths after a code fence that opens on a list item's line is still found`() {
        for (block in listOf("- ```kotlin\n  val a = \"\$b\$\"\n  ```\n", "1. ```\n   \$b\$\n   ```\n", "> - ```\n>   \$b\$\n>   ```\n", "- 1. ```\n     \$b\$\n     ```\n")) {
            val prepared = prepareMath("$block\nso \$x\$")
            assertEquals("$block\nso ${placeholderFor(0)}", prepared.markdown)
            assertEquals(listOf("x"), prepared.formulas.map { it.latex })
        }
    }

    @Test
    fun `an unclosed fence runs to the end`() {
        val text = "```\n\$x\$"
        assertEquals(text, prepareMath(text).markdown)
    }

    @Test
    fun `private use characters of the text's own don't stop its maths`() {
        val glyph = "```\n\uE0A0 main\n```\nso \$x\$ and \$y\$"
        val prepared = prepareMath(glyph)
        assertEquals(listOf("x", "y"), prepared.formulas.map { it.latex })
        assertEquals("```\n\uE0A0 main\n```\nso ${placeholderFor(0, prepared.base)} and ${placeholderFor(1, prepared.base)}", prepared.markdown)
        assertEquals("y", prepared.formulaAt(placeholderFor(1, prepared.base))?.latex)
        // The text's own are never taken for a formula, wherever they stand.
        for (own in listOf("\uE000", "\uE001", "\uE002\uE004", "\uF8FF")) {
            val found = prepareMath("$own \$x\$ $own \$y\$")
            assertEquals(2, found.formulas.size, own)
            own.forEach { assertEquals(null, found.formulaAt(it), own) }
            assertEquals("$own ${placeholderFor(0, found.base)} $own ${placeholderFor(1, found.base)}", found.markdown)
        }
    }

    @Test
    fun `with no private use characters free the text is left alone`() {
        val text = (PLACEHOLDER_BASE until PLACEHOLDER_BASE + MAX_INLINE_FORMULAS).joinToString("") { it.toChar().toString() } + " \$x\$"
        assertEquals(text, prepareMath(text).markdown)
        assertEquals(emptyList(), formulas(text))
    }

    @Test
    fun `an empty display block is left as it is, and the text before it stays once`() {
        for (text in listOf("Intro\n> $$\n> $$", "Intro\n> \\[\n> \\]\nAfter", "Intro\n> $$\n>\n> $$\n> more", "> $$ >\n> $$")) {
            val prepared = prepareMath(text)
            val back = prepared.formulas.foldIndexed(prepared.markdown) { i, all, f -> all.replace(placeholderFor(i).toString(), f.source) }
            assertEquals(text, back)
        }
        assertEquals(emptyList(), formulas("Intro\n> $$\n> $$"))
        // Its closing line doesn't open another block.
        assertEquals("> $$\n> $$\n> text\n> ```math\n> x\n> ```\n", prepareMath("> $$\n> $$\n> text\n> $$\n> x\n> $$").markdown)
    }

    @Test
    fun `plain text is returned as is`() {
        val text = "No maths here, just words."
        assertTrue(prepareMath(text).markdown === text)
    }

    @Test
    fun `fence regions cover whole lines`() {
        val text = "a\n```\nb\n```\nc"
        assertEquals(listOf(2 until 12), codeFenceRegions(text))
    }

    @Test
    fun `a minus in maths is set as a minus sign, text keeps its hyphens`() {
        assertEquals("n \\mathbin{\u2212} 1", mathMinus("n - 1"))
        assertEquals("x_i \\mathbin{\u2212} \\bar{x}", mathMinus("x_i - \\bar{x}"))
        assertEquals("a \\mathbin{\u2212} b \\text{well-known {x-y}} \\mathbin{\u2212}c", mathMinus("a - b \\text{well-known {x-y}} -c"))
        assertEquals("x^2", mathMinus("x^2"))
    }
}
