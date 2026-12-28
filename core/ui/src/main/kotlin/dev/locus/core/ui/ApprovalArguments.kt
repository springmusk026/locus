package dev.locus.core.ui

import android.content.ClipboardManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.LineHeightStyle
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.data.device.PhoneIntents
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.directionShown
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.R as DesignR
import dev.locus.core.designsystem.rememberCopyFeedback
import java.text.BreakIterator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** How much of a call's arguments Details shows in place; the rest is a tap away ([ApprovalArgumentsSheet]). */
internal const val ARGUMENTS_SHOWN_CHARS = 3000

/** A call's arguments as Details shows them: the first [ARGUMENTS_SHOWN_CHARS] characters, and how many more there are. */
internal data class ShownArguments(val shown: String, val hidden: Int, val full: String)

/**
 * Cuts [text] at [limit] characters, never silently (#682): [ShownArguments.hidden] counts what's left out, and
 * [ShownArguments.full] keeps all of it for the full view. A surrogate pair isn't split at the cut.
 */
internal fun shownArguments(text: String, limit: Int = ARGUMENTS_SHOWN_CHARS): ShownArguments {
    if (text.length <= limit) return ShownArguments(text, 0, text)
    val cut = if (limit > 0 && Character.isHighSurrogate(text[limit - 1])) limit - 1 else limit
    return ShownArguments(text.substring(0, cut), text.length - cut, text)
}

/**
 * The tool's name and its arguments, pretty-printed and selectable. Past [ARGUMENTS_SHOWN_CHARS] characters a line
 * says how many more there are, and Show all opens them whole: a second command at the end of a long argument must
 * not be out of sight.
 */
@Composable
internal fun ApprovalArguments(request: ApprovalRequest, limit: Int = ARGUMENTS_SHOWN_CHARS) {
    val arguments = remember(request.argumentsJson, limit) { shownArguments(prettyJson(request.argumentsJson), limit) }
    var showAll by rememberSaveable(request.key) { mutableStateOf(false) }
    Column {
        SupportingText(request.toolName, style = LocusType.chip)
        CodeSurface(Modifier.fillMaxWidth()) {
            SelectionContainer { Text(directionShown(arguments.shown), Modifier.padding(Spacing.sm), style = LocusType.code) }
        }
        if (arguments.hidden > 0) HiddenCharacters(arguments.hidden) { showAll = true }
        ShowAllSheet(WholeOf(arguments.full, toolName = request.toolName).takeIf { showAll }) { showAll = false }
    }
}

/** What a Show all opens: a [text] whole, under the tool's name or a [title] of its own. */
internal data class WholeOf(val text: String, val toolName: String? = null, val title: String? = null)

/** The sheet for [whole], open while it is set. Its words are its own, so it leaves with them when the card has moved on to the next request. */
@Composable
internal fun ShowAllSheet(whole: WholeOf?, onDismiss: () -> Unit) {
    SheetFor(whole) { ApprovalArgumentsSheet(it.toolName, it.text, onDismiss, title = it.title) }
}

/** How much of the full arguments one piece of [ApprovalArgumentsSheet]'s lazy list holds. */
internal const val ARGUMENTS_CHUNK_CHARS = 2000

/**
 * [text] in pieces of at most [size] characters for the full view's lazy list, so hundreds of kilobytes of arguments
 * aren't laid out as one block (#687). A piece ends at a line end when there is one in its second half, else at
 * [size], one character earlier when that would split an emoji. Joined, the pieces are [text] exactly.
 */
internal fun argumentChunks(text: String, size: Int = ARGUMENTS_CHUNK_CHARS): List<String> {
    require(size > 1)
    if (text.length <= size) return listOf(text)
    val graphemes = BreakIterator.getCharacterInstance().apply { setText(text) }
    val out = mutableListOf<String>()
    var start = 0
    while (start < text.length) {
        val end = (start + size).coerceAtMost(text.length)
        val cut = if (end < text.length) chunkEnd(text, start, end, graphemes) else end
        out += text.substring(start, cut)
        start = cut
    }
    return out
}

/**
 * Where a piece from [start] that may run to [end] stops: after a line end in its second half (one right at [end]
 * included, so the next piece doesn't open on an empty line), else after a space there, so the seam looks like a
 * soft wrap, else on the last whole character (grapheme) before [end].
 */
private fun chunkEnd(text: String, start: Int, end: Int, graphemes: BreakIterator): Int {
    val half = start + (end - start) / 2
    val newline = text.lastIndexOf('\n', end)
    val space = text.lastIndexOf(' ', end - 1)
    val boundary = if (graphemes.isBoundary(end)) end else graphemes.preceding(end)
    return when {
        newline >= half -> newline + 1
        space >= half -> space + 1
        boundary > start -> boundary
        Character.isHighSurrogate(text[end - 1]) -> end - 1
        else -> end
    }
}

/** A piece as its own text drawn under the one before: the line end it was split at is the gap between them. */
internal fun chunkLine(chunk: String): String = chunk.removeSuffix("\n")

/**
 * A call's arguments whole, in a sheet ([title]: another text of the call's, by its own name). The text is a lazy list of pieces ([argumentChunks]), so only what's on screen
 * is laid out; each piece is selectable, TalkBack reads them in order, and Copy puts the whole text on the clipboard
 * (marked sensitive, as arguments can hold a secret), since a selection can't run past a piece.
 */
@Composable
internal fun ApprovalArgumentsSheet(toolName: String?, arguments: String, onDismiss: () -> Unit, chunkChars: Int = ARGUMENTS_CHUNK_CHARS, title: String? = null) {
    val chunks = remember(arguments, chunkChars) { argumentChunks(arguments, chunkChars) }
    val context = LocalContext.current
    val copied = rememberCopyFeedback()
    val label = title ?: stringResource(R.string.ui_approval_arguments_title)
    LocusSheet(
        title = label,
        subtitle = toolName,
        onDismiss = onDismiss,
        action = stringResource(if (copied.shown) R.string.ui_approval_arguments_copied else DesignR.string.common_copy),
        onAction = {
            // Too large for the clipboard's binder call: nothing is copied, and the pieces stay selectable.
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            val done = clipboard != null && runCatching { clipboard.setPrimaryClip(PhoneIntents.sensitiveClip(label, arguments)) }.isSuccess
            if (done) copied.copied()
        },
        scrollable = false,
    ) {
        CodeSurface(Modifier.fillMaxWidth().weight(1f, fill = false).padding(bottom = Spacing.xl)) {
            LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(Spacing.sm)) {
                itemsIndexed(chunks, key = { i, _ -> i }) { _, chunk ->
                    // Untrimmed line heights, so the line where two pieces meet is spaced like any other.
                    SelectionContainer { Text(directionShown(chunkLine(chunk)), Modifier.fillMaxWidth(), style = LocusType.code.copy(lineHeightStyle = UNTRIMMED)) }
                }
            }
        }
    }
}

private val UNTRIMMED = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)

internal fun formatCount(n: Int): String = java.text.NumberFormat.getIntegerInstance().format(n)

private val prettyPrinter = Json { prettyPrint = true }

fun prettyJson(json: String): String =
    runCatching { prettyPrinter.encodeToString(JsonObject.serializer(), Json.parseToJsonElement(json) as JsonObject) }.getOrDefault(json)
