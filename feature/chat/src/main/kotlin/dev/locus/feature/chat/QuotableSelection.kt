package dev.locus.feature.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/**
 * A reply's text, selectable, with Quote in the selection's toolbar beside Copy (docs/design/quote-reply.md,
 * "Selection") where the screen quotes ([LocalQuoteHandler]) and [quotable] says this text may be quoted (a reply,
 * not a thought), and Read from here with [readFrom]. Elsewhere it's a plain [SelectionContainer].
 */
@Composable
internal fun QuotableSelection(quotable: Boolean, readFrom: ReadFromHere? = null, content: @Composable () -> Unit) {
    val handler = LocalQuoteHandler.current?.takeIf { quotable }
    if (handler == null && readFrom == null) SelectionContainer(content = content)
    else QuotableSelection(onQuote = handler?.let { it::quote }, readFrom = readFrom, content = content)
}

/** Read from here for a reply ([ReadFrom]): [markdown] is the text its blocks were drawn from. */
@Immutable
internal class ReadFromHere(val markdown: String, val onRead: (ReadFrom) -> Unit)

/**
 * The selection with Quote: [onQuote] gets the selected text as [QuoteText] joins it, then the selection clears. With
 * [readFrom], the toolbar also reads the reply aloud from where the selection begins, when that is in text it reads.
 * The toolbar gathers its entries from the selection's ancestors, so the entry sits on a box around the container.
 */
@Composable
internal fun QuotableSelection(onQuote: ((String) -> Unit)?, state: SelectionState = rememberSelectionState(), readFrom: ReadFromHere? = null, content: @Composable () -> Unit) {
    val label = stringResource(R.string.chat_quote_action)
    val readLabel = stringResource(R.string.chat_readaloud_from_here)
    val quote by rememberUpdatedState(onQuote)
    val read by rememberUpdatedState(readFrom)
    Box(
        Modifier.appendTextContextMenuComponents {
            quote?.let { onText ->
                item(QuoteMenuKey, label) {
                    val text = QuoteText.of(state.selectedTexts)
                    state.clear()
                    close()
                    if (text.isNotBlank()) onText(text)
                }
            }
            read?.let { here ->
                ReadFrom.of(here.markdown, state.selectedTexts)?.let { from ->
                    item(ReadFromMenuKey, readLabel) {
                        state.clear()
                        close()
                        here.onRead(from)
                    }
                }
            }
        },
    ) {
        SelectionContainer(state, content = content)
    }
}

/** The Quote entry's key in the selection's toolbar. */
internal object QuoteMenuKey

/** The Read from here entry's. */
internal object ReadFromMenuKey
