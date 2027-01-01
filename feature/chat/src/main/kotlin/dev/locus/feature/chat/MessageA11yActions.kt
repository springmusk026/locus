package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction

/**
 * What a message's Rewind and Summarise do, for TalkBack's Actions menu: the same inputs [HistoryMenuItems] takes
 * (given without its "close the menu first").
 */
internal class HistoryA11y(
    val actions: MessageActions,
    val running: Boolean,
    val onRewind: () -> Unit,
    val onSummarise: () -> Unit,
    val leaveOut: LeaveOutItem? = null,
)

/**
 * Rewind here, Summarise from here and Leave out of the context as custom actions. Mirrors [HistoryMenuItems]: an entry the menu greys
 * (running, or an unavailable reason) is left out.
 */
@Composable
internal fun historyCustomActions(history: HistoryA11y?): List<CustomAccessibilityAction> {
    val resources = LocalResources.current
    val rewind = stringResource(R.string.chat_history_rewind)
    val summarise = stringResource(R.string.chat_history_summarise)
    val leaveOut = history?.leaveOut?.let { stringResource(it.label) }
    if (history == null) return emptyList()
    return buildList {
        if (rewindUnavailableText(resources, history.running, history.actions.rewind) == null) {
            add(CustomAccessibilityAction(rewind) { history.onRewind(); true })
        }
        if (summariseUnavailableText(resources, history.running, history.actions.summarise) == null) {
            add(CustomAccessibilityAction(summarise) { history.onSummarise(); true })
        }
        history.leaveOut?.takeIf { it.offered && leaveOut != null }?.let { item ->
            add(CustomAccessibilityAction(leaveOut.orEmpty()) { item.set(!item.leftOut); true })
        }
    }
}

/** What an assistant reply's buttons and More menu do, for [replyCustomActions]; null where the menu has no such item. */
internal class ReplyA11y(
    val text: String,
    val archive: Boolean,
    val copy: () -> Unit,
    /** The turn's regenerate, when the turn can be regenerated here (a turn, branches enabled); not in an [archive]. */
    val regenerate: (() -> Unit)?,
    val reading: Boolean,
    val readAloud: () -> Unit,
    val shareMarkdown: () -> Unit,
    val shareImage: () -> Unit,
    val fork: () -> Unit,
    val history: HistoryA11y?,
    val saveWorkflow: (() -> Unit)?,
    val receipt: (() -> Unit)?,
    val whatWasSent: () -> Unit,
    val report: (() -> Unit)?,
    /** Quote reply: the whole reply into the composer's quotes; null where nothing can be quoted (docs/design/quote-reply.md). */
    val quote: (() -> Unit)? = null,
)

/**
 * TalkBack's Actions menu for an assistant reply. Mirrors the reply's buttons and More menu in `AssistantText`, same
 * order (a reply of pictures alone has none of those that need words): Copy, Quote reply (where the chat quotes), Regenerate, Read aloud or Stop reading, Share as Markdown and as image (a reply with text), then
 * (not in an archive) Fork, Rewind and Summarise, then Save as workflow, Run details, (not in an archive) What was
 * sent, and Report. "What was sent" keeps that label even when the request wasn't kept: the menu's "(not kept)"
 * needs a log lookup, too costly on every recomposition, and the sheet it opens says why nothing can be shown.
 */
@Composable
internal fun replyCustomActions(reply: ReplyA11y): List<CustomAccessibilityAction> {
    val copy = stringResource(R.string.chat_screen_copy)
    val quote = stringResource(R.string.chat_quote_reply)
    val regenerate = stringResource(R.string.chat_screen_regenerate)
    val read = stringResource(if (reply.reading) R.string.chat_screen_stop_reading else R.string.chat_screen_read_aloud)
    val markdown = stringResource(R.string.chat_share_reply_markdown)
    val image = stringResource(R.string.chat_share_reply_image)
    val fork = stringResource(R.string.chat_screen_fork)
    val workflow = stringResource(R.string.chat_receipt_save_workflow)
    val receipt = stringResource(R.string.chat_receipt_title)
    val sent = stringResource(R.string.chat_sent_title)
    val report = stringResource(R.string.chat_report_menu)
    val history = historyCustomActions(reply.history.takeUnless { reply.archive })
    return buildList {
        if (reply.text.isNotBlank()) add(CustomAccessibilityAction(copy) { reply.copy(); true })
        reply.quote?.let { run -> add(CustomAccessibilityAction(quote) { run(); true }) }
        reply.regenerate?.let { run -> if (!reply.archive) add(CustomAccessibilityAction(regenerate) { run(); true }) }
        if (reply.text.isNotBlank()) add(CustomAccessibilityAction(read) { reply.readAloud(); true })
        if (reply.text.isNotBlank()) {
            add(CustomAccessibilityAction(markdown) { reply.shareMarkdown(); true })
            add(CustomAccessibilityAction(image) { reply.shareImage(); true })
        }
        if (!reply.archive) {
            add(CustomAccessibilityAction(fork) { reply.fork(); true })
            addAll(history)
        }
        reply.saveWorkflow?.let { save -> add(CustomAccessibilityAction(workflow) { save(); true }) }
        reply.receipt?.let { open -> add(CustomAccessibilityAction(receipt) { open(); true }) }
        if (!reply.archive) add(CustomAccessibilityAction(sent) { reply.whatWasSent(); true })
        reply.report?.let { send -> add(CustomAccessibilityAction(report) { send(); true }) }
    }
}
