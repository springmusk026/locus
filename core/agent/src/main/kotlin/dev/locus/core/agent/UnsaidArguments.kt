package dev.locus.core.agent

import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.KeyNames
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * [rows] for every argument of a call that the texts beside them don't say, in the order it came in, and [withheld], the
 * names of those whose row says only that the value isn't shown (it may be a secret; Details has it).
 */
class UnsaidArguments(val rows: List<ApprovalPreview.Row>, val withheld: Set<String>)

/**
 * What a call is read by, beside its card's rows for the rest: [line], the words that stand for it, and [drawn], the texts
 * shown each in a place of its own (a message, a change's file and lines).
 *
 * The line of a call of Locus's own may say what stands right in the arguments: a value as a word of its own, a tool as it is
 * worded (`create_issue` is "Create issue"), a switch that is on by its name. [parts] are the values the line was made with, said
 * even where it joins two of them ("a/b#12"). [byAgent]: the words are a coding agent's own, which can be about anything, so they
 * say nothing but the one value they consist of: "Tidy up, keeps a.txt" has a.txt in it and says the opposite of deleting it.
 */
class CallTexts(val line: String, val drawn: List<String> = emptyList(), val parts: List<String> = emptyList(), val byAgent: Boolean = false)

/**
 * The arguments [names] that the card shows in another way (a command in its block, a message in the tool's own list): they have
 * no row, and what the texts repeat of them says nothing about another argument. [empties]: how many with nothing in them that
 * way shows; any more have a row like the rest.
 */
class ShownElsewhere(val names: Set<String> = emptySet(), val empties: Int = 0)

/**
 * What [texts] leave out of [args]. A value counts as said once: a word of a text that says one argument doesn't also say another
 * of the same value, and the longest is looked for first, so a word inside a message says nothing about a second argument. A
 * value with nothing in it ("", null, []) is never said, since it may clear something: it has a row wherever it is given.
 *
 * [secrets] are arguments never printed, beside every one whose name is a credential's ([KeyNames.holdsSecret]) or whose text
 * is a credential's header ([readsAsCredential]), at any depth.
 */
fun unsaidArguments(args: JsonObject, texts: CallTexts, secrets: Set<String> = emptySet(), elsewhere: ShownElsewhere = ShownElsewhere()): UnsaidArguments {
    val reader = ArgumentReader(secrets)
    val values = reader.read(args)
    val (there, here) = values.partition { it.path.first() in elsewhere.names }
    val said = SaidValues(texts, alone = here.size == 1, there.toSet()).among(values)
    val left = here.filterNot { it in said } + there.filter { it.empty }.drop(elsewhere.empties)
    val withheld = left.filter { it.secret }
    val twice = left.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
    fun label(value: ArgumentValue) = if (value.name in twice) value.path.joinToString(".") else value.name
    val rows = if (left.size - withheld.size > MOST_ROWS) {
        listOf(textRow(reader.withoutSecrets(JsonObject(args - elsewhere.names)).toString())) + left.filter { it.secret || it in there }.map { row(it, label(it), texts) }
    } else {
        left.map { value -> row(value, label(value), texts) }
    }
    return UnsaidArguments(rows, withheld.map { it.name }.toSet())
}

private fun row(value: ArgumentValue, label: String, texts: CallTexts): ApprovalPreview.Row = when {
    value.secret -> notShownRow(label)
    value.empty -> emptyRow(label, value.text)
    // What follows the start in the line is its text, whatever the argument is called.
    !texts.byAgent && value.path.size == 1 && cutIn(texts.line, value.text) -> textRow(value.text)
    else -> ApprovalPreview.Row(label, value.text)
}

/** One value among a call's arguments: a text, a number, a switch, or one with nothing in it (a blank text, null, an empty object or list). */
private class ArgumentValue(val path: List<String>, val text: String, val kind: Kind = Kind.PLAIN) {
    enum class Kind { PLAIN, SWITCH, EMPTY, SECRET }

    val name: String get() = path.last()
    val empty: Boolean get() = kind == Kind.EMPTY
    val secret: Boolean get() = kind == Kind.SECRET
    val switch: Boolean get() = kind == Kind.SWITCH
}

/** Reads a call's arguments value by value, knowing which are secrets. */
private class ArgumentReader(private val secrets: Set<String>) {
    fun read(args: JsonObject): List<ArgumentValue> = members(args, emptyList()).toList()

    private fun members(o: JsonObject, path: List<String>): Sequence<ArgumentValue> =
        o.asSequence().flatMap { (name, value) -> values(value, path + name, secret(o, name, path.isEmpty())) }

    /** Whether the member [name] of [o] is a secret: by its own name, or by the one beside it (`{"name": "X-API-Key", "value": "…"}`). */
    private fun secret(o: JsonObject, name: String, top: Boolean): Boolean = top && name in secrets || KeyNames.holdsSecret(name) ||
        name == "value" && KeyNames.PAIR_NAMES.any { pair -> (o[pair] as? JsonPrimitive)?.takeIf { it.isString }?.let { KeyNames.holdsSecret(it.content) } == true }

    private fun values(e: JsonElement, path: List<String>, secret: Boolean): Sequence<ArgumentValue> = when {
        nothing(e) -> sequenceOf(ArgumentValue(path, e.toString(), ArgumentValue.Kind.EMPTY))
        // A switch holds no secret, whatever it's called.
        e is JsonPrimitive && !e.isString && e.booleanOrNull != null -> sequenceOf(ArgumentValue(path, e.content, ArgumentValue.Kind.SWITCH))
        secret || credential(e) -> sequenceOf(ArgumentValue(path, "", ArgumentValue.Kind.SECRET))
        e is JsonObject -> members(e, path)
        e is JsonArray -> e.asSequence().flatMap { values(it, path, false) }
        else -> sequenceOf(ArgumentValue(path, (e as JsonPrimitive).content))
    }

    private fun credential(e: JsonElement): Boolean = e is JsonPrimitive && e.isString && readsAsCredential(e.content)

    private fun nothing(e: JsonElement): Boolean = when (e) {
        is JsonNull -> true
        is JsonPrimitive -> e.content.isBlank()
        is JsonObject -> e.isEmpty()
        is JsonArray -> e.isEmpty()
    }

    fun withoutSecrets(o: JsonObject, top: Boolean = true): JsonObject = JsonObject(
        o.filterNot { (name, value) -> secret(o, name, top) || credential(value) }.mapValues { (_, value) -> withoutSecrets(value) },
    )

    private fun withoutSecrets(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> withoutSecrets(e, top = false)
        is JsonArray -> JsonArray(e.filterNot(::credential).map(::withoutSecrets))
        else -> e
    }
}

/**
 * Which values [texts] say, each text with what it already said taken out. [alone]: there is one value, beside those shown
 * [elsewhere].
 */
private class SaidValues(private val texts: CallTexts, private val alone: Boolean, private val elsewhere: Set<ArgumentValue>) {
    private var line = texts.line.oneLine()
    private val drawn = texts.drawn.toMutableList()
    private val parts = texts.parts.map { it.oneLine() }.toMutableList()

    /** The longest first, and a switch last: only what no value says of the line can name one. */
    fun among(values: List<ArgumentValue>): Set<ArgumentValue> =
        values.filterNot { it.empty || it.secret }.sortedWith(compareBy<ArgumentValue> { it.switch }.thenByDescending { it.text.length }).filter(::says).toSet()

    private fun says(value: ArgumentValue): Boolean {
        val shown = !value.switch && drawn.indices.filter { i -> take(drawn[i], linesIn(drawn[i], value.text)) { drawn[i] = it } }.isNotEmpty()
        val worded = mayBeWorded(value) && take(line, inLine(value)) { line = it }
        if (!worded && !value.switch) take(line, startIn(line, value.text.oneLine())) { line = it }
        return shown || worded
    }

    /** Whether the line can say [value] at all ([CallTexts]). */
    private fun mayBeWorded(value: ArgumentValue): Boolean = when {
        value in elsewhere -> true
        texts.byAgent -> alone && !value.switch && texts.line.oneLine() == value.text.oneLine()
        else -> value.path.size == 1
    }

    private fun inLine(value: ArgumentValue): IntRange? {
        val word = value.text.oneLine()
        return when {
            // One that is off ("private": false) can't be said by its name alone.
            value.switch -> if (value.text == "true") wordIn(line, worded(value.name), worded(line)) else null
            // Each part once, as each word.
            parts.remove(word) -> wordIn(line, word) ?: line.indexOf(word).takeIf { it >= 0 }?.let { it until it + word.length }
            else -> wordIn(line, word) ?: if (!texts.byAgent && NAME.matches(word)) wordIn(line, worded(word), worded(line)) else null
        }
    }

    private inline fun take(text: String, at: IntRange?, left: (String) -> Unit): Boolean {
        if (at != null) left(text.replaceRange(at, TAKEN))
        return at != null
    }

    private companion object {
        /** A name as a tool words it: `create_issue` is said as "Create issue". */
        val NAME = Regex("[A-Za-z][A-Za-z0-9_-]{1,63}")

        fun worded(text: String): String = buildString(text.length) { text.forEach { append(if (it == '_' || it == '-') ' ' else it.lowercaseChar()) } }
    }
}

internal fun textRow(text: String): ApprovalPreview.Row = ApprovalLineText(ApprovalPhrase.ROW_TEXT).let { ApprovalPreview.Row(it.english, text, labelText = it) }

private fun notShownRow(name: String): ApprovalPreview.Row = ApprovalLineText(ApprovalPhrase.ROW_VALUE_NOT_SHOWN).let { ApprovalPreview.Row(name, it.english, valueText = it) }

/** "empty", for a value with nothing in it; spaces stand as they were sent ([json]). */
private fun emptyRow(name: String, json: String): ApprovalPreview.Row =
    if (json in NOTHING) ApprovalPreview.Row(name, "").orEmpty() else ApprovalPreview.Row(name, json)

/** This row, saying "empty" where it would show nothing. */
internal fun ApprovalPreview.Row.orEmpty(): ApprovalPreview.Row =
    if (value.isEmpty() && valueText == null) ApprovalLineText(ApprovalPhrase.ROW_VALUE_EMPTY).let { copy(value = it.english, valueText = it) } else this

private val NOTHING = setOf("\"\"", "null", "[]", "{}")

/** Whether [line] shows only the start of [text]. */
private fun cutIn(line: String, text: String): Boolean {
    val start = text.trim().lineSequence().first().oneLine().take(CUT_START)
    return start.length in 2..<text.oneLine().length && start in line
}

/** Where [line] shows the start of [text] and leaves the rest out, as far as it goes: what stands there is that text's, and says nothing else. */
private fun startIn(line: String, text: String): IntRange? = line.indices
    .map { at -> at until at + sameFrom(line, at, text) }
    .filter { it.count() >= CUT_START || it.count() > 1 && (line.getOrNull(it.last + 1) ?: '…') in CUT_ENDS }
    .maxByOrNull { it.count() }

private fun sameFrom(line: String, at: Int, text: String): Int {
    var n = 0
    while (n < text.length && at + n < line.length && line[at + n] == text[n]) n++
    return n
}

/** What stands where a text was cut: its mark, or the quote that closes it. */
private const val CUT_ENDS = "…”\"'\n"

/** How much of a text's start has to stand in the line for the line to be a cut of it. */
private const val CUT_START = 40

/** More values than this read better as the arguments they came in. */
private const val MOST_ROWS = 40
