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
 * What [texts], the ones shown whole, leave out of [args]. A value counts as said once: a word of a text that says one
 * argument doesn't also say another of the same value, and the longest is looked for first, so a word inside a message
 * says nothing about a second argument. [line] is the text that may show only the start of a value.
 *
 * [secrets] are arguments never printed, beside every one whose name is a credential's ([KeyNames.holdsSecret]), at any
 * depth. An empty value has a row where it is passed on (inside an object, or anywhere with [passedOn]), since there it
 * may clear something; at the top of a call of Locus's own it is an argument left out.
 *
 * [elsewhere] are arguments the card shows in another way (a command in its block, a message in the tool's own list): they
 * have no row, and what the texts repeat of them says nothing about another argument.
 */
fun unsaidArguments(
    args: JsonObject,
    texts: List<String>,
    line: String = "",
    secrets: Set<String> = emptySet(),
    passedOn: Boolean = false,
    elsewhere: Set<String> = emptySet(),
): UnsaidArguments {
    val values = ArgumentReader(secrets, passedOn).read(args)
    val shown = ShownTexts(texts)
    val said = values.filter { !it.empty && !it.secret }.sortedByDescending { it.text.length }.filter(shown::says).toSet()
    val left = values.filterNot { it in said || it.path.first() in elsewhere }
    val (withheld, open) = left.partition { it.secret }
    val twice = left.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
    fun label(value: ArgumentValue) = if (value.name in twice) value.path.joinToString(".") else value.name
    val rows = when {
        open.size > MOST_ROWS -> listOf(textRow(ArgumentReader(secrets, passedOn).withoutSecrets(JsonObject(args - elsewhere)).toString())) + withheld.map { notShownRow(label(it)) }
        else -> left.map { value ->
            when {
                value.secret -> notShownRow(label(value))
                cutIn(line, value.text) -> textRow(value.text)
                else -> ApprovalPreview.Row(label(value), value.text)
            }
        }
    }
    return UnsaidArguments(rows, withheld.map { it.name }.toSet())
}

/** One value among a call's arguments: a text, a number, a switch, or an object or list with nothing in it. */
private class ArgumentValue(val path: List<String>, val text: String, val on: Boolean = false, val empty: Boolean = false, val secret: Boolean = false) {
    val name: String get() = path.last()
}

/** Reads a call's arguments value by value, knowing which are secrets. */
private class ArgumentReader(private val secrets: Set<String>, private val passedOn: Boolean) {
    fun read(args: JsonObject): List<ArgumentValue> = members(args, emptyList()).toList()

    private fun members(o: JsonObject, path: List<String>): Sequence<ArgumentValue> =
        o.asSequence().flatMap { (name, value) -> values(value, path + name, secret(o, name, path.isEmpty())) }

    /** Whether the member [name] of [o] is a secret: by its own name, or by the one beside it (`{"name": "X-API-Key", "value": "…"}`). */
    private fun secret(o: JsonObject, name: String, top: Boolean): Boolean = top && name in secrets || KeyNames.holdsSecret(name) ||
        name == "value" && KeyNames.PAIR_NAMES.any { pair -> (o[pair] as? JsonPrimitive)?.takeIf { it.isString }?.let { KeyNames.holdsSecret(it.content) } == true }

    private fun values(e: JsonElement, path: List<String>, secret: Boolean): Sequence<ArgumentValue> = when {
        nothing(e) -> if (path.size > 1 || passedOn) sequenceOf(ArgumentValue(path, e.toString(), empty = true)) else emptySequence()
        // A switch holds no secret, whatever it's called.
        e is JsonPrimitive && !e.isString && e.booleanOrNull != null -> sequenceOf(ArgumentValue(path, e.content, on = e.content == "true"))
        secret -> sequenceOf(ArgumentValue(path, "", secret = true))
        e is JsonObject -> members(e, path)
        e is JsonArray -> e.asSequence().flatMap { values(it, path, false) }
        else -> sequenceOf(ArgumentValue(path, (e as JsonPrimitive).content))
    }

    private fun nothing(e: JsonElement): Boolean = when (e) {
        is JsonNull -> true
        is JsonPrimitive -> e.content.isBlank()
        is JsonObject -> e.isEmpty()
        is JsonArray -> e.isEmpty()
    }

    fun withoutSecrets(o: JsonObject, top: Boolean = true): JsonObject = JsonObject(
        o.filterNot { (name, _) -> secret(o, name, top) }.mapValues { (_, value) -> withoutSecrets(value) },
    )

    private fun withoutSecrets(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> withoutSecrets(e, top = false)
        is JsonArray -> JsonArray(e.map(::withoutSecrets))
        else -> e
    }
}

/** The texts on show, each with what it already said taken out. Line breaks and spaces count as one space. */
private class ShownTexts(texts: List<String>) {
    private val left = texts.map { it.oneLine() }.toMutableList()

    fun says(value: ArgumentValue): Boolean {
        var found = false
        left.forEachIndexed { i, text ->
            val at = place(text, value) ?: return@forEachIndexed
            left[i] = text.replaceRange(at, TAKEN)
            found = true
        }
        return found
    }

    /** Where [text] says [value]: for a switch that is on, its name. One that is off ("private": false) can't be said by its name alone. */
    private fun place(text: String, value: ArgumentValue): IntRange? {
        val word = value.text.oneLine()
        return when {
            value.on -> wordIn(worded(text), worded(value.name))
            else -> wordIn(text, word) ?: if (NAME.matches(word)) wordIn(worded(text), worded(word)) else null
        }
    }

    private companion object {
        /** No letter, digit or space, so nothing is found across it. */
        const val TAKEN = "\u0000"

        /** A name as a tool words it: `create_issue` is said as "Create issue". */
        val NAME = Regex("[A-Za-z][A-Za-z0-9_-]{1,63}")

        fun worded(text: String): String = buildString(text.length) { text.forEach { append(if (it == '_' || it == '-') ' ' else it.lowercaseChar()) } }
    }
}

/** Where [text] has [word] (one or more) on its own: "main" isn't said by "domain", nor 5 by "500". */
private fun wordIn(text: String, word: String): IntRange? = generateSequence(text.indexOf(word)) { text.indexOf(word, it + 1) }.takeWhile { it >= 0 }.firstOrNull { at ->
    val end = at + word.length
    !(at > 0 && text[at - 1].isLetterOrDigit() && word.first().isLetterOrDigit()) &&
        !(end < text.length && text[end].isLetterOrDigit() && word.last().isLetterOrDigit())
}?.let { it until it + word.length }

internal fun textRow(text: String): ApprovalPreview.Row = ApprovalLineText(ApprovalPhrase.ROW_TEXT).let { ApprovalPreview.Row(it.english, text, labelText = it) }

private fun notShownRow(name: String): ApprovalPreview.Row = ApprovalLineText(ApprovalPhrase.ROW_VALUE_NOT_SHOWN).let { ApprovalPreview.Row(name, it.english, valueText = it) }

/** Whether [line] shows only the start of [text]: what follows is its text, whatever the argument is called. */
private fun cutIn(line: String, text: String): Boolean {
    val start = text.trim().lineSequence().first().oneLine().take(CUT_START)
    return start.length in 2..<text.oneLine().length && start in line
}

private fun String.oneLine(): String = replace(SPACES, " ").trim()

private val SPACES = Regex("\\s+")

/** How much of a text's start has to stand in the line for the line to be a cut of it. */
private const val CUT_START = 40

/** More values than this read better as the arguments they came in. */
private const val MOST_ROWS = 40
