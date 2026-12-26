package dev.locus.core.markdown.code

/**
 * How tags work in a language. [braces] opens code of that grammar in the text and among a tag's attributes (JSX,
 * Svelte, Vue's `{{ }}`). [templates] is code of another language, anywhere (`<?php … ?>`). [embedded] are the tags whose
 * content is code.
 */
internal class Markup(
    val jsx: Boolean = false,
    val braces: (() -> Grammar)? = null,
    val templates: List<Hole> = emptyList(),
    val embedded: Map<String, () -> Grammar> = emptyMap(),
) {
    /** An attribute's value: no escapes, and it may span lines. */
    val values: List<Quote> = listOf("\"", "'").map { Quote(it, lines = true, escape = Escape.None, holes = templates) }
}

/**
 * The text of a page or an XML file (which never ends), or of a JSX element: opened at its first tag, and closed with the
 * tag that brings [depth] back to none.
 */
internal class TextFrame(val markup: Markup, private val grammar: Grammar) : Frame() {
    private var depth = 0

    override fun step(scanner: CodeScanner) {
        val c = scanner.code[scanner.at]
        when {
            c == '<' -> if (!template(scanner) && !declaration(scanner) && !tag(scanner)) scanner.at++
            c == '{' && markup.braces != null -> openBraces(scanner, markup.braces)
            c == '&' -> entity(scanner)
            else -> while (scanner.at < scanner.limit && scanner.code[scanner.at] !in "<{&") scanner.at++
        }
    }

    private fun template(scanner: CodeScanner): Boolean {
        val hole = markup.templates.firstOrNull { scanner.sees(it.open) }
        val grammar = hole?.grammar
        if (hole == null || grammar == null) return false
        scanner.take(scanner.at + hole.open.length, CodeRole.Metadata)
        scanner.open(CodeFrame(grammar(), hole.close))
        return true
    }

    /** `<!-- -->`, `<![CDATA[ ]]>`, `<!DOCTYPE html>`, `<?xml ?>`. */
    private fun declaration(scanner: CodeScanner): Boolean {
        val at = scanner.at
        val (close, role) = when {
            markup.jsx -> null
            scanner.sees("<!--") -> "-->" to CodeRole.Comment
            scanner.sees("<![CDATA[") -> "]]>" to null
            scanner.sees("<!") -> ">" to CodeRole.Metadata
            scanner.sees("<?") -> "?>" to CodeRole.Metadata
            else -> null
        } ?: return false
        scanner.take(minOf(scanner.find(close, at + 2) + close.length, scanner.limit), role)
        return true
    }

    private fun tag(scanner: CodeScanner): Boolean {
        val closing = scanner.charAt(scanner.at + 1) == '/'
        val name = scanner.at + if (closing) 2 else 1
        val first = scanner.charAt(name)
        val named = first.isLetter() || first == '_' || markup.jsx && first == '>'
        if (!named) return false
        scanner.take(name, CodeRole.Mark)
        val end = nameEnd(scanner, name)
        val word = scanner.code.substring(name, end)
        scanner.take(end, CodeRole.Tag)
        scanner.open(TagFrame(this, grammar, word.lowercase(), closing))
        return true
    }

    private fun entity(scanner: CodeScanner) {
        val at = scanner.at
        val end = scanner.find(";", at, minOf(at + LONGEST_ENTITY, scanner.limit))
        val named = scanner.charAt(end) == ';' && end > at + 1 && (at + 1 until end).all { scanner.code[it].isLetterOrDigit() || scanner.code[it] == '#' }
        scanner.take(if (named) end + 1 else at + 1, if (named) CodeRole.Literal else null)
    }

    /** [scanner] is past the tag [name]: a script's or a style's content, or the end of a JSX element. */
    fun afterTag(scanner: CodeScanner, name: String, closing: Boolean, empty: Boolean) {
        if (markup.jsx) {
            if (closing) depth-- else if (!empty) depth++
            if (depth <= 0) scanner.close()
        } else if (!closing && !empty) {
            markup.embedded[name]?.let { scanner.embed(closingTag(scanner, name), it()) }
        }
    }

    /** This wasn't a tag after all: JSX code goes on as code, unless an element around it is open. */
    fun notATag(scanner: CodeScanner) {
        if (markup.jsx && depth <= 0) scanner.close()
    }

    private companion object {
        const val LONGEST_ENTITY = 12
    }
}

private fun openBraces(scanner: CodeScanner, grammar: () -> Grammar) {
    scanner.take(scanner.at + 1, CodeRole.Mark)
    scanner.open(CodeFrame(grammar(), "}"))
}

/** Where `</script` stands, whatever its script holds: a page's parser looks for nothing else. */
private fun closingTag(scanner: CodeScanner, name: String): Int {
    var i = scanner.at
    while (i < scanner.limit && !(scanner.code[i] == '<' && scanner.sees("</$name", i, ignoreCase = true))) i++
    return i
}

/** The end of a tag's or an attribute's name: `my-tag`, `v-on:click.prevent`, `Menu.Item`. */
private fun nameEnd(scanner: CodeScanner, from: Int): Int {
    var i = from
    while (i < scanner.limit && (scanner.code[i].isLetterOrDigit() || scanner.code[i] in "-_:.@#$")) i++
    return i
}

/** Inside `<a href="#top" …>`, after its name. */
internal class TagFrame(private val text: TextFrame, private val grammar: Grammar, private val name: String, private val closing: Boolean) : Frame() {
    /** After an attribute's `=`. */
    private var value = false

    override fun step(scanner: CodeScanner) {
        val c = scanner.code[scanner.at]
        val markup = text.markup
        when {
            c <= ' ' -> scanner.at++
            c == '>' -> finish(scanner, empty = false)
            c == '/' && scanner.charAt(scanner.at + 1) == '>' -> finish(scanner, empty = true)
            c == '"' || c == '\'' -> quoted(scanner, markup.values.first { it.open[0] == c })
            c == '{' && markup.braces != null -> openBraces(scanner, markup.braces)
            c == '<' -> lessThan(scanner)
            markup.jsx && c in ";(),&|" -> abandon(scanner)
            else -> attribute(scanner, c)
        }
        if (c > ' ') value = c == '='
    }

    private fun finish(scanner: CodeScanner, empty: Boolean) {
        scanner.take(scanner.at + if (empty) 2 else 1, CodeRole.Mark)
        scanner.close()
        text.afterTag(scanner, name, closing, empty)
    }

    private fun quoted(scanner: CodeScanner, quote: Quote) {
        scanner.open(QuoteFrame(quote, grammar))
        scanner.take(scanner.at + 1, quote.role)
    }

    /** A template's code in the tag (`<a <?= $b ?>>`), or the next tag. */
    private fun lessThan(scanner: CodeScanner) {
        if (!text.markup.jsx && text.markup.templates.any { scanner.sees(it.open) }) text.step(scanner) else abandon(scanner)
    }

    /** What can't stand in a tag: this one was never closed, or was a type in angle brackets. */
    private fun abandon(scanner: CodeScanner) {
        scanner.close()
        text.notATag(scanner)
    }

    private fun attribute(scanner: CodeScanner, c: Char) {
        val end = nameEnd(scanner, scanner.at)
        when {
            end > scanner.at -> scanner.take(end, if (value) CodeRole.Text else CodeRole.Attribute)
            else -> scanner.take(scanner.at + 1, if (c == '=') CodeRole.Mark else null)
        }
    }
}

/** JSX: a tag where a value could start. The element is a value too, once closed. */
internal fun jsx(markup: () -> Markup, generics: Boolean) = Special { scanner, frame ->
    val next = scanner.charAt(scanner.at + 1)
    val element = scanner.code[scanner.at] == '<' && !frame.afterValue && (next.isLetter() || next == '>') && !(generics && generic(scanner))
    if (element) {
        frame.afterValue = true
        scanner.open(TextFrame(markup(), frame.grammar))
    }
    element
}

/** TypeScript's `<T,>(x: T) => x`, `<T extends Key>(…)` and `<T>(…)`: a function's type parameters, not an element. */
private fun generic(scanner: CodeScanner): Boolean {
    val end = nameEnd(scanner, scanner.at + 1)
    return scanner.charAt(end) == ',' || scanner.sees(" extends ", end) || scanner.sees(">(", end) && end - scanner.at <= LONGEST_PARAMETER && scanner.code[scanner.at + 1].isUpperCase()
}

/** `<T1`: a longer name before `>(` is an element's. */
private const val LONGEST_PARAMETER = 3
