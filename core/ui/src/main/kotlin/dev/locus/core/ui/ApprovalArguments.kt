package dev.locus.core.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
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
            SelectionContainer { Text(arguments.shown, Modifier.padding(Spacing.sm), style = LocusType.code) }
        }
        if (arguments.hidden > 0) {
            SupportingText(
                pluralStringResource(R.plurals.ui_approval_arguments_hidden, arguments.hidden, formatCount(arguments.hidden)),
                Modifier.padding(top = Spacing.xs),
            )
            TextButton(onClick = { showAll = true }, contentPadding = PaddingValues(horizontal = Spacing.sm)) {
                Text(stringResource(R.string.ui_approval_arguments_show_all))
            }
        }
        if (showAll) ApprovalArgumentsSheet(request.toolName, arguments.full, onDismiss = { showAll = false })
    }
}

/** A call's arguments whole, in a scrolling sheet, selectable. */
@Composable
internal fun ApprovalArgumentsSheet(toolName: String, arguments: String, onDismiss: () -> Unit) {
    LocusSheet(title = stringResource(R.string.ui_approval_arguments_title), subtitle = toolName, onDismiss = onDismiss) {
        CodeSurface(Modifier.fillMaxWidth().padding(bottom = Spacing.xl)) {
            SelectionContainer { Text(arguments, Modifier.padding(Spacing.sm), style = LocusType.code) }
        }
    }
}

private fun formatCount(n: Int): String = java.text.NumberFormat.getIntegerInstance().format(n)

private val prettyPrinter = Json { prettyPrint = true }

internal fun prettyJson(json: String): String =
    runCatching { prettyPrinter.encodeToString(JsonObject.serializer(), Json.parseToJsonElement(json) as JsonObject) }.getOrDefault(json)
