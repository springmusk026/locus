package dev.locus.core.agent

import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.UnseenText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * What an approval shows of a call, worked out once, when it is asked: the rows of its card, and what they and its line
 * leave out. Every surface goes by this result; none looks at its own words again to guess whether they are all there is
 * (docs/design/approvals-waiting.md, "Where an approval can be answered").
 */

/**
 * [preview] is what the card shows under its line and its command block. [notShown] names each argument the card has no
 * value of: a value that may be a secret, and a page element's ref the line has no name for. [lineSaysAll]: the line on
 * its own is the whole call, so a surface that has only the line may offer to allow it.
 */
class CardContent(val preview: ApprovalPreview?, val notShown: Set<String>, val lineSaysAll: Boolean)

/**
 * The card's content for [args] under [line] (the tool's [Tool.approvalText]; null: [Tool.describe]). The tool's own field
 * list ([Tool.preview]) stands first; every argument that neither it nor the line nor the command block says has a row after it.
 */
suspend fun Tool.cardContent(args: JsonObject, line: ApprovalLineText?): CardContent {
    val own = preview(args) ?: ApprovalPreview(emptyList())
    val words = line?.english ?: describe(args)
    val nameless = line?.phrase in NAMELESS
    val ref = if (refersToPage(args, line)) setOf("ref") else emptySet()
    val rest = JsonObject(args - ref)
    val parts = line?.args.orEmpty().filterIsInstance<String>()
    val left = unsaidArguments(rest, CallTexts(words, own.rows.map { it.value }, parts), unprintedArguments, own.elsewhere(args))
    val lineOnly = own.diff == null && own.memory == null && own.rows.all { saysWhole(words, it.value) } && !nameless
    return CardContent(
        preview = own.copy(rows = own.rows.map { it.orEmpty() }, rest = left.rows).takeUnless { it.isEmpty },
        notShown = if (nameless) left.withheld + ref else left.withheld,
        lineSaysAll = lineOnly && saysCall(CallTexts(words, parts = parts), rest, unprintedArguments),
    )
}

/**
 * The arguments the tool's own list says in its own way, and the command block's. A row of its own with nothing in it, or a
 * change whose lines are there, shows an argument with nothing in it.
 */
private fun ApprovalPreview.elsewhere(args: JsonObject): ShownElsewhere =
    ShownElsewhere(
        covered() + commandName(args),
        empties = when {
            !diff?.lines.isNullOrEmpty() -> Int.MAX_VALUE
            // A memory's change is drawn in a view of its own, not as these rows.
            memory != null -> 0
            else -> rows.count { it.value.isEmpty() }
        },
    )

/** The arguments the tool's own list says in its own way; a file's change that couldn't be worked out says nothing of what would be written. */
private fun ApprovalPreview.covered(): Set<String> = says.takeUnless { diff != null && diff.lines.isEmpty() && diff.state != FileDiff.State.NEW_FILE }.orEmpty()

/** Whether a line of Locus's own ([texts]) says every argument in [args]. For a command, the folder it runs in anyway and its time limit need no word. */
private fun saysCall(texts: CallTexts, args: JsonObject, secrets: Set<String>): Boolean {
    val counts = if (commandOf(args) == null) args else JsonObject(args.filterNot { (name, value) -> value is JsonPrimitive && goesWithoutSaying(name, value) })
    return unsaidArguments(counts, texts, secrets).rows.isEmpty()
}

/**
 * Whether [words], a coding agent's own ([CallTexts.byAgent]) with the command on a line of its own ([commandShown]), say every
 * argument in [args]. The folder counts too: where an agent works isn't Locus's to know.
 */
fun agentSaysCall(words: String, args: JsonObject, commandShown: Boolean): Boolean =
    unsaidArguments(args, CallTexts(words, byAgent = true), elsewhere = if (commandShown) ShownElsewhere(commandName(args)) else ShownElsewhere()).rows.isEmpty()

private fun goesWithoutSaying(name: String, value: JsonPrimitive): Boolean = if (value.isString) name == "cwd" && value.content in DEFAULT_FOLDER else name in TIME_LIMITS && value !is JsonNull

/** The call's `command` argument (run_command, ssh_exec, a coding agent's shell call) as sent; null when there's none, it's blank, or the JSON doesn't parse. */
fun approvalCommand(argumentsJson: String): String? = argumentsOf(argumentsJson)?.let(::commandOf)

/** The command the card shows in a block of its own: only a text right in the arguments. */
private fun commandOf(args: JsonObject): String? = (args["command"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

/** The name of the argument that block shows, if there is one. */
private fun commandName(args: JsonObject): Set<String> = if (commandOf(args) != null) setOf("command") else emptySet()

/** [argumentsJson] as an object; null when it is anything else. */
fun argumentsOf(argumentsJson: String): JsonObject? = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()

/** Whether `ref` is a browser tool's name for an element of the page, which [line] is about; any other tool's is an argument like the rest. */
private fun refersToPage(args: JsonObject, line: ApprovalLineText?): Boolean =
    (line?.phrase in NAMES_ELEMENT || line?.phrase in NAMELESS) && (args["ref"] as? JsonPrimitive)?.let { it.isString && PAGE_REF.matches(it.content) } == true

private val PAGE_REF = Regex("e\\d+")

/** Lines that name the element they are about. */
private val NAMES_ELEMENT = setOf(
    ApprovalPhrase.BROWSER_TAP_NAMED, ApprovalPhrase.BROWSER_TYPE_NAMED, ApprovalPhrase.BROWSER_TYPE_NAMED_SUBMIT,
    ApprovalPhrase.BROWSER_CHOOSE_NAMED, ApprovalPhrase.BROWSER_PRESS_NAMED,
)

/** Lines that can't say which button or field they are about. */
private val NAMELESS = setOf(
    ApprovalPhrase.BROWSER_TAP, ApprovalPhrase.BROWSER_TYPE_FIELD, ApprovalPhrase.BROWSER_TYPE_FIELD_SUBMIT,
    ApprovalPhrase.BROWSER_CHOOSE_ON, ApprovalPhrase.BROWSER_PRESS_ON, ApprovalPhrase.BROWSER_UPLOAD,
)

private val DEFAULT_FOLDER = setOf(".", "/workspace", "/workspace/")
private val TIME_LIMITS = setOf("timeout", "timeout_seconds", "timeout_ms")

/**
 * The card's rows for a copy that keeps no file change (a parked card, a proposal): what the change said of the arguments
 * stands as rows then.
 */
fun ApprovalPreview.storedRows(summary: String, argumentsJson: String): List<ApprovalPreview.Row> {
    val args = argumentsOf(argumentsJson).takeIf { diff != null } ?: return allRows
    return rows + unsaidArguments(args, CallTexts(summary, rows.map { it.value }), elsewhere = ShownElsewhere(commandName(args))).rows
}

/**
 * The card for a copy kept without rows, from before they were: every argument [line] doesn't say. One called `value` is named
 * only, since what it is set on may make it a secret. Null when there is none.
 */
fun rowsOfArguments(line: String, argumentsJson: String): ApprovalPreview? {
    val args = argumentsOf(argumentsJson) ?: return null
    return ApprovalPreview(emptyList(), rest = unsaidArguments(args, CallTexts(line), setOf("value"), ShownElsewhere(commandName(args))).rows).takeUnless { it.isEmpty }
}

/**
 * Whether a surface that shows [ApprovalRequest.summary] and nothing else may offer to allow the call: a plain ask
 * ([ApprovalRequest.inAppOnly]) that the summary says whole, with nothing in it such a surface can't show. The surface must
 * also show all of the summary.
 */
val ApprovalRequest.answerableOutside: Boolean get() = inAppOnly == null && lineSaysAll && showsAsWritten(summary)

/** Whether a surface that writes nothing out ([UnseenText.written]) shows [text] as it is: no hidden and no control character, line ends aside. */
fun showsAsWritten(text: String): Boolean = !UnseenText.isIn(text) && text.none { it != '\n' && it.isISOControl() }
