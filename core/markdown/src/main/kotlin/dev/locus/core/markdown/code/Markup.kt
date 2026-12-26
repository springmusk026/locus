package dev.locus.core.markdown.code

/**
 * How tags work in a language. [braces] opens code of that grammar in the text and among a tag's attributes (JSX,
 * Svelte, Vue's `{{ }}`). [templates] is code of another language, anywhere (`<?php … ?>`). [embedded] are the tags whose
 * content is code; with [embeddedIn], only in a page whose first tag is one of these (`<style>` in Android's resources is
 * no stylesheet). [blocks]: Svelte's `{#if …}` and `{/if}`.
 */
internal class Markup(
    val jsx: Boolean = false,
    val braces: (() -> Grammar)? = null,
    val templates: List<Hole> = emptyList(),
    val embedded: Map<String, () -> Grammar> = emptyMap(),
    val embeddedIn: Set<String>? = null,
    val blocks: Boolean = false,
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

    /** The first tag's name. */
    private var root: String? = null

    override fun step(scanner: CodeScanner) {
        val c = scanner.code[scanner.at]
        when {
            c == '<' -> if (!template(scanner) && !declaration(scanner) && !tag(scanner)) scanner.at++
            c == '{' && markup.braces != null -> openBraces(scanner, markup.braces, markup.blocks)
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
        val word = scanner.code.substring(name, end).lowercase()
        if (root == null) root = word
        scanner.take(end, CodeRole.Tag)
        scanner.open(TagFrame(this, grammar, word, closing, nameEnd = end))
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
            markup.embedded[name]?.takeIf { markup.embeddedIn == null || root in markup.embeddedIn }?.let { scanner.embed(closingTag(scanner, name), it()) }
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

private fun openBraces(scanner: CodeScanner, grammar: () -> Grammar, blocks: Boolean) {
    scanner.take(scanner.at + 1, CodeRole.Mark)
    // The block's word too: the slash of `{/if}` is no regex's.
    if (blocks && scanner.charAt(scanner.at) in "#/:@") scanner.take(scanner.past(scanner.at + 1) { scanner.code[it].isLetter() }, CodeRole.Keyword)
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

/** Inside `<a href="#top" …>`, after its name, which ends at [nameEnd]. */
internal class TagFrame(
    private val text: TextFrame,
    private val grammar: Grammar,
    private val name: String,
    private val closing: Boolean,
    private val nameEnd: Int,
) : Frame() {
    /** After an attribute's `=`. */
    private var value = false

    override fun step(scanner: CodeScanner) {
        val c = scanner.code[scanner.at]
        val markup = text.markup
        when {
            c <= ' ' -> scanner.at++
            c == '>' -> finish(scanner, empty = false)
            c == '/' -> slash(scanner)
            c == '"' || c == '\'' -> quoted(scanner, markup.values.first { it.open[0] == c })
            c == '{' && markup.braces != null -> openBraces(scanner, markup.braces, markup.blocks)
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

    /** The end of an empty tag, or a comment: JSX has those of its code among a tag's attributes. */
    private fun slash(scanner: CodeScanner) {
        val comment = if (text.markup.jsx) SlashComments.firstOrNull { scanner.sees(it.open) } else null
        when {
            scanner.sees("/>") -> finish(scanner, empty = true)
            comment == null || !scanner.comment(comment, close = null) -> attribute(scanner, '/')
        }
    }

    /**
     * JSX: the types of `<Table<User> rows={…}>`, up to the bracket that closes them. Elsewhere a template's code in the
     * tag (`<a <?= $b ?>>`). Or the next tag.
     */
    private fun lessThan(scanner: CodeScanner) {
        val jsx = text.markup.jsx
        when {
            jsx && !closing && scanner.at == nameEnd -> {
                scanner.take(scanner.at + 1, CodeRole.Mark)
                scanner.open(CodeFrame(grammar, ">"))
            }
            !jsx && text.markup.templates.any { scanner.sees(it.open) } -> text.step(scanner)
            else -> abandon(scanner)
        }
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
    if (scanner.code[scanner.at] == '<' && !frame.afterValue && namedAsKeyword(scanner, frame.grammar)) frame.afterValue = true
    val element = scanner.code[scanner.at] == '<' && !frame.afterValue && (next.isLetter() || next == '>') && !(generics && generic(scanner))
    if (element) {
        frame.afterValue = true
        scanner.open(TextFrame(markup(), frame.grammar))
    }
    element
}

/** In `get<User>(…)` and `from<to`, a keyword right before the bracket is a name, unless a value can follow it (`return<b>`). */
private fun namedAsKeyword(scanner: CodeScanner, grammar: Grammar): Boolean {
    var start = scanner.at
    while (start > 0 && grammar.inWord(scanner.code[start - 1])) start--
    return start < scanner.at && scanner.code.substring(start, scanner.at) !in BEFORE_VALUE
}

private val BEFORE_VALUE = words("return yield await default case do else in of typeof void throw delete")

/** TypeScript's `<T,>(x: T) => x`, `<T extends Key>(…)`, `<T = Key>(…)` and `<T>(…)`: a function's type parameters, not an element. */
private fun generic(scanner: CodeScanner): Boolean {
    val name = scanner.at + 1
    val end = nameEnd(scanner, name)
    return scanner.charAt(end) == ',' || scanner.sees(" extends ", end) || scanner.sees(" = ", end) || scanner.sees("const ", name) ||
        scanner.sees(">(", end) && scanner.code[name].isUpperCase() && (end == name + 1 || startsParameters(scanner, end + 2)) && !closesOnLine(scanner, name, end)
}

/** Whether what stands from [from] on, after a bracket, looks like a function's parameters: `x: T`, `x?: T`, `...rest`, `{ url }`, none, or a line break. */
private fun startsParameters(scanner: CodeScanner, from: Int): Boolean {
    val end = scanner.past(from) { scanner.code[it].isLetterOrDigit() || scanner.code[it] in "_$" }
    val next = scanner.charAt(end)
    return if (end == from) next in ")\r\n.{[" else next == ':' || next == '?' && scanner.charAt(end + 1) == ':'
}

/** Whether the element whose name stands from [name] until [end] is closed soon and on its line: then it's an element, whatever its text looks like. */
private fun closesOnLine(scanner: CodeScanner, name: Int, end: Int): Boolean {
    val until = minOf(end + CLOSED_WITHIN, scanner.lineEnd(), scanner.limit)
    return scanner.find("</" + scanner.code.substring(name, end) + ">", end, until) < until
}

private const val CLOSED_WITHIN = 200
