package dev.locus.feature.chat

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalResources
import dev.locus.core.agent.QuotedReplies
import dev.locus.core.designsystem.LocalNetworkGate
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusFeedback
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.QuotedPassage

/** What a chat's view model does with quotes (docs/design/quote-reply.md); remembered once per view model, so it's stable. */
@Stable
internal class QuoteActions(
    /** Quotes selected text. */
    val add: (String) -> QuoteAdd = { QuoteAdd.EMPTY },
    /** Quotes a whole reply, its Markdown. */
    val addWhole: (String) -> QuoteAdd = { QuoteAdd.EMPTY },
    val remove: (id: String) -> Unit = {},
    val setComment: (id: String, comment: String) -> Unit = { _, _ -> },
)

/**
 * Quote and Quote reply in a chat's replies: quotes through [actions], then says so. Shortened or at the limit, the
 * chat's feedback message says that; added, [added] goes up, so the composer brings up the box and the keyboard and
 * TalkBack hears "Quote added" ([ComposerQuoteCards]). One instance per screen, so the rows reading it don't recompose.
 */
@Stable
internal class QuoteHandler(
    private val actions: QuoteActions,
    private val feedback: LocusFeedback,
    private val resources: Resources,
) {
    /** How many quotes this screen added; each new value focuses the box once. */
    var added by mutableIntStateOf(0)
        private set

    /** Quotes text selected in a reply. */
    fun quote(text: String) = said(actions.add(text))

    /** Quotes a whole reply ([markdown], its source: what Copy gives). */
    fun quoteReply(markdown: String) = said(actions.addWhole(markdown))

    private fun said(result: QuoteAdd) {
        when (result) {
            QuoteAdd.FULL -> feedback.show(resources.getString(R.string.chat_quote_full, QuotedReplies.MAX_QUOTES), Tone.Caution)
            QuoteAdd.SHORTENED -> feedback.show(resources.getString(R.string.chat_quote_shortened_notice))
            QuoteAdd.ADDED, QuoteAdd.EMPTY -> Unit
        }
        if (result == QuoteAdd.ADDED || result == QuoteAdd.SHORTENED) added++
    }
}

/**
 * The [QuoteHandler] for this screen's replies, made once from [actions] with the screen's [feedback]; null where
 * nothing can be quoted ([actions] null).
 */
@Composable
internal fun rememberQuoteHandler(actions: QuoteActions?, feedback: LocusFeedback = Locus.feedback): QuoteHandler? {
    val resources = LocalResources.current
    return remember(actions, feedback, resources) { actions?.let { QuoteHandler(it, feedback, resources) } }
}

/**
 * Quoting from the replies under it: set by the two chat screens around their live transcript rows, null everywhere
 * else (an imported archive, a helper's transcript, a side question, a reply's picture), where a reply's selection
 * is a plain one and its menu has no Quote reply.
 */
// A local, as LocalLinkContext is: it reaches the Markdown renderer's selection, which takes no parameters of ours.
@Suppress("CompositionLocalAllowlist")
internal val LocalQuoteHandler = compositionLocalOf<QuoteHandler?> { null }

/** The composer's quotes: what waits ([quotes]), what quoting did ([handler]) and the cards' Remove and comment. */
@Stable
internal class ComposerQuotes(
    val quotes: List<QuotedPassage>,
    val handler: QuoteHandler?,
    val actions: QuoteActions,
)

/**
 * What a chat screen's composer and replies share about quotes: [quotes] waiting and [actions], with the handler for
 * the replies only while the composer takes a quote ([available]); null where nothing can be quoted ([actions] null).
 */
@Composable
internal fun rememberComposerQuotes(actions: QuoteActions?, quotes: List<QuotedPassage>, feedback: LocusFeedback, available: Boolean): ComposerQuotes? {
    val handler = rememberQuoteHandler(actions, feedback)?.takeIf { available }
    return remember(actions, quotes, handler) { actions?.let { ComposerQuotes(quotes, handler, it) } }
}

/** The box takes a message: always while the task runs (it queues), else unless an approval of this chat's own waits. */
internal val ChatUiState.composerOpen: Boolean
    get() = run.running || pendingApproval.let { it == null || it.origin != null }

/** What voice mode sends with: as the box's Send, through the local network check, but the quotes stay for the box. */
@Composable
internal fun rememberSendSpoken(viewModel: ChatViewModel, network: LocalNetworkGate): (String) -> Unit = remember(viewModel, network) {
    { text: String -> network.run(viewModel.uiState.value.provider?.baseUrl.orEmpty()) { viewModel.sendSpoken(text) } }
}
