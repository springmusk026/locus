package dev.locus.core.agent

import dev.locus.core.model.ApprovalPhrase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * What a surface without the approval card (a notification, Telegram, voice) may do with an approval: it has only
 * [ApprovalRequest.summary] to show, so it offers a yes only where that says all of the call. Everything else is
 * answered on the card in Locus (docs/design/approvals-waiting.md, "Where an approval can be answered").
 */

/** The call's `command` argument (run_command, ssh_exec, a coding agent's shell call) as sent; null when there's none, it's blank, or the JSON doesn't parse. */
fun approvalCommand(argumentsJson: String): String? {
    val args = parsed(argumentsJson) as? JsonObject
    val command = args?.get("command") as? JsonPrimitive
    return command?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
}

/**
 * Whether [ApprovalRequest.summary] alone says all the call does: nothing on the card goes beyond it (the message that
 * will be sent, a note, a file's change), and it names every piece of text the call was given.
 */
val ApprovalRequest.saidInSummary: Boolean
    get() = summaryText?.phrase !in UNNAMED && preview.let { it == null || it.diff == null && it.memory == null && it.rows.all { row -> row.value in summary } } &&
        saysAll(summary, argumentsJson)

/**
 * Whether a surface that shows [ApprovalRequest.summary] and nothing else may offer to allow the call: a plain ask
 * ([ApprovalRequest.inAppOnly]) that the summary says whole. The surface must also show all of the summary.
 */
val ApprovalRequest.answerableOutside: Boolean get() = inAppOnly == null && saidInSummary

/**
 * Whether [text] has every value in [argumentsJson]; false when the arguments can't be read. A working folder that is the
 * default and a time limit need no word, and a page element's ref is named by its line.
 */
fun saysAll(text: String, argumentsJson: String): Boolean = unsaid(text, argumentsJson)?.isEmpty() == true

/** The values in [argumentsJson] that [text] doesn't say ([saysAll]), each by its argument's name; null when they can't be read. */
fun unsaid(text: String, argumentsJson: String): List<Pair<String, String>>? = when {
    argumentsJson.trim() in text -> emptyList()
    else -> parsed(argumentsJson)?.let { args -> values(args).filterNot { says(text, it) }.map { it.name to it.text }.toList() }
}

private fun parsed(argumentsJson: String): JsonElement? = runCatching { Json.parseToJsonElement(argumentsJson) }.getOrNull()

/** A name as a tool words it: `create_issue` is said as "Create issue". */
private val NAME = Regex("[A-Za-z][A-Za-z0-9_-]{1,63}")

private fun worded(text: String): String = text.replace('_', ' ').replace('-', ' ').lowercase()

/** Whether [text] says [value]: for a switch that is on, its name. One that is off ("private": false) can't be said by its name alone. */
private fun says(text: String, value: Value): Boolean = when {
    value.on -> hasWord(worded(text), worded(value.name))
    else -> value.text.isBlank() || hasWord(text, value.text) || NAME.matches(value.text) && hasWord(worded(text), worded(value.text))
}

/** Whether [text] has [word] (one or more) on its own: "main" isn't said by "domain", nor 5 by "500". */
internal fun hasWord(text: String, word: String): Boolean = generateSequence(text.indexOf(word)) { text.indexOf(word, it + 1) }.takeWhile { it >= 0 }.any { at ->
    val end = at + word.length
    !(at > 0 && text[at - 1].isLetterOrDigit() && word.first().isLetterOrDigit()) &&
        !(end < text.length && text[end].isLetterOrDigit() && word.last().isLetterOrDigit())
}

private class Value(val name: String, val text: String, val on: Boolean)

/** What a text has to say of [element], the value of [name]: each string, number and switch. */
private fun values(element: JsonElement, name: String = ""): Sequence<Value> = when (element) {
    JsonNull -> emptySequence()
    is JsonPrimitive -> sequenceOf(Value(name, element.content, on = !element.isString && element.content == "true"))
        .filterNot { name == "ref" && PAGE_REF.matches(it.text) || name == "cwd" && it.text in DEFAULT_FOLDER || !element.isString && name in TIME_LIMITS }
    is JsonArray -> element.asSequence().flatMap { values(it, name) }
    is JsonObject -> element.asSequence().flatMap { (key, value) -> values(value, key) }
}

/** A page snapshot's name for an element; another tool's `ref` (a branch) is a value like any other. */
private val PAGE_REF = Regex("e\\d+")
private val TIME_LIMITS = setOf("timeout", "timeout_seconds", "timeout_ms")

/** Lines that can't say which button or field they are about. */
private val UNNAMED = setOf(
    ApprovalPhrase.BROWSER_TAP, ApprovalPhrase.BROWSER_TYPE_FIELD, ApprovalPhrase.BROWSER_TYPE_FIELD_SUBMIT,
    ApprovalPhrase.BROWSER_CHOOSE_ON, ApprovalPhrase.BROWSER_PRESS_ON,
)

private val DEFAULT_FOLDER = setOf(".", "/workspace", "/workspace/")
