package dev.locus.core.agent

import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import kotlinx.serialization.json.JsonObject

/**
 * [Tool.preview], or, for a tool without one, a row for each value its line ([Tool.describe]) leaves out or shows only the
 * start of (a request's body, a connector's arguments, a long reminder): the card never asks about words it doesn't show.
 * A value that may be a secret ([Tool.unprintedArguments]) gets a row that says so.
 */
internal suspend fun Tool.cardPreview(args: JsonObject): ApprovalPreview? {
    preview(args)?.let { return it }
    val said = describe(args).oneLine()
    val unprinted = args.keys.filter { it in unprintedArguments }.map(::unprintedRow)
    val printed = JsonObject(args - unprintedArguments)
    // The card shows a command in its own block; a text said on one line is said, whatever its line breaks.
    val left = unsaid(said, printed.toString()).orEmpty().filterNot { (name, value) -> name == "command" || value.length > 1 && hasWord(said, value.oneLine()) && value !in SWITCHES }
    return when {
        left.isEmpty() && unprinted.isEmpty() -> null
        left.size > MOST_ROWS -> ApprovalPreview(listOf(textRow(printed.toString())) + unprinted)
        else -> ApprovalPreview(unprinted + left.map { (name, value) -> if (cutIn(said, value)) textRow(value) else ApprovalPreview.Row(name, value) })
    }
}

private fun textRow(text: String): ApprovalPreview.Row = ApprovalLineText(ApprovalPhrase.ROW_TEXT).let { ApprovalPreview.Row(it.english, text, labelText = it) }

private fun unprintedRow(name: String): ApprovalPreview.Row = ApprovalLineText(ApprovalPhrase.ROW_VALUE_NOT_SHOWN).let { ApprovalPreview.Row(name, it.english, valueText = it) }

/** Whether the line [said] shows only the start of [text]: what follows is its text, whatever the argument is called. */
private fun cutIn(said: String, text: String): Boolean {
    val start = text.trim().lineSequence().first().oneLine().take(CUT_START)
    return start.length in 2..<text.oneLine().length && start in said
}

private fun String.oneLine(): String = replace(SPACES, " ").trim()

private val SPACES = Regex("\\s+")
private val SWITCHES = setOf("true", "false")

/** How much of a text's start has to stand in the line for the line to be a cut of it. */
private const val CUT_START = 40

/** More values than this read better as the arguments they came in. */
private const val MOST_ROWS = 40
