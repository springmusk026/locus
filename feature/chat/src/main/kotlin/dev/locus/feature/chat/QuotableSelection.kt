package dev.locus.feature.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/**
 * A reply's text, selectable, with Quote in the selection's toolbar beside Copy (docs/design/quote-reply.md,
 * "Selection") where the screen quotes ([LocalQuoteHandler]) and [quotable] says this text may be quoted (a reply,
 * not a thought). Elsewhere it's a plain [SelectionContainer].
 */
@Composable
internal fun QuotableSelection(quotable: Boolean, content: @Composable () -> Unit) {
    val handler = LocalQuoteHandler.current?.takeIf { quotable }
    if (handler == null) SelectionContainer(content = content) else QuotableSelection(onQuote = handler::quote, content = content)
}

/**
 * The selection with Quote: [onQuote] gets the selected text as [QuoteText] joins it, then the selection clears.
 * The toolbar gathers its entries from the selection's ancestors, so the entry sits on a box around the container.
 */
@Composable
internal fun QuotableSelection(onQuote: (String) -> Unit, state: SelectionState = rememberSelectionState(), content: @Composable () -> Unit) {
    val label = stringResource(R.string.chat_quote_action)
    val quote by rememberUpdatedState(onQuote)
    Box(
        Modifier.appendTextContextMenuComponents {
            item(QuoteMenuKey, label) {
                val text = QuoteText.of(state.selectedTexts)
                state.clear()
                close()
                if (text.isNotBlank()) quote(text)
            }
        },
    ) {
        SelectionContainer(state, content = content)
    }
}

/** The Quote entry's key in the selection's toolbar. */
internal object QuoteMenuKey
