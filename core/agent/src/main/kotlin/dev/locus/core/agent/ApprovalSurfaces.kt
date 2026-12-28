package dev.locus.core.agent

import dev.locus.core.model.ApprovalLineText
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
 * default, a time limit and a switch that is off need no word, and a page element's ref is named by its line.
 */
fun saysAll(text: String, argumentsJson: String): Boolean {
    if (argumentsJson.trim() in text) return true
    return parsed(argumentsJson)?.let(::values)?.all { it.isBlank() || says(text, it) || NAME.matches(it) && says(worded(text), worded(it)) } == true
}

/**
 * [Tool.preview], or, for a tool without one whose [Tool.describe] shows only the start of a text it was given (a
 * reminder, a commit message, SQL), that text whole: the card never asks about words it cut.
 */
internal suspend fun Tool.cardPreview(args: JsonObject): ApprovalPreview? {
    preview(args)?.let { return it }
    val said = describe(args).oneLine()
    val label = ApprovalLineText(ApprovalPhrase.ROW_TEXT)
    val cut = args.values.filterIsInstance<JsonPrimitive>().filter { it.isString }.map { it.content }.filter { text ->
        val start = text.trim().lineSequence().first().oneLine().take(CUT_START)
        start.isNotEmpty() && start in said && text.oneLine() !in said
    }
    return cut.takeIf { it.isNotEmpty() }?.let { texts -> ApprovalPreview(texts.map { ApprovalPreview.Row(label.english, it, labelText = label) }) }
}

private fun String.oneLine(): String = replace(SPACES, " ").trim()

private val SPACES = Regex("\\s+")

/** How much of a text's start has to stand in the line for the line to be a cut of it. */
private const val CUT_START = 40

private fun parsed(argumentsJson: String): JsonElement? = runCatching { Json.parseToJsonElement(argumentsJson) }.getOrNull()

/** A name as a tool words it: `create_issue` is said as "Create issue". */
private val NAME = Regex("[A-Za-z][A-Za-z0-9_-]{1,63}")

private fun worded(text: String): String = text.replace('_', ' ').replace('-', ' ').lowercase()

/** Whether [text] has [value] as a word or words of its own: "main" isn't said by "domain", nor 5 by "500". */
private fun says(text: String, value: String): Boolean = generateSequence(text.indexOf(value)) { text.indexOf(value, it + 1) }.takeWhile { it >= 0 }.any { at ->
    val end = at + value.length
    !(at > 0 && text[at - 1].isLetterOrDigit() && value.first().isLetterOrDigit()) &&
        !(end < text.length && text[end].isLetterOrDigit() && value.last().isLetterOrDigit())
}

/** What a text has to say of [element]: each string and number, and the name of each switch that is on. */
private fun values(element: JsonElement): Sequence<String> = values(element, "")

private fun values(element: JsonElement, key: String): Sequence<String> = when (element) {
    JsonNull -> emptySequence()
    is JsonPrimitive -> sequenceOf(if (!element.isString && element.content == "true") key else element.content)
        .filterNot { key == "ref" || key == "cwd" && it in DEFAULT_FOLDER || !element.isString && (key in TIME_LIMITS || element.content == "false") }
    is JsonArray -> element.asSequence().flatMap { values(it, key) }
    is JsonObject -> element.asSequence().flatMap { (name, value) -> values(value, name) }
}

private val TIME_LIMITS = setOf("timeout", "timeout_seconds", "timeout_ms")

/** Lines that can't say which button or field they are about. */
private val UNNAMED = setOf(
    ApprovalPhrase.BROWSER_TAP, ApprovalPhrase.BROWSER_TYPE_FIELD, ApprovalPhrase.BROWSER_TYPE_FIELD_SUBMIT,
    ApprovalPhrase.BROWSER_CHOOSE_ON, ApprovalPhrase.BROWSER_PRESS_ON,
)

private val DEFAULT_FOLDER = setOf(".", "/workspace", "/workspace/")
