package dev.locus.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import dev.locus.core.agent.ApprovalAnswer
import dev.locus.core.agent.ApprovalRequest

/** What the approval card's buttons do, for [approvalCardCustomActions]: the same handlers its answers and Details call. */
internal class ApprovalCardA11yActions(
    val request: ApprovalRequest,
    /** False where the card shows no answers (an expired proposal or parked approval): Details only. */
    val answerable: Boolean,
    val allowLabel: String,
    val denyLabel: String,
    val onAnswer: (Boolean) -> Unit,
    val onRemember: (ApprovalAnswer) -> Unit,
    /** Opens the reason sheet, as Deny's long press does; null where Deny has no reason. */
    val onDenyWithReason: (() -> Unit)?,
    /** Details' label: "Hide details" while the card shows them. */
    val detailsShown: Boolean,
    val onDetails: () -> Unit,
    /** Scrolls on while the card hasn't shown all of what it asks: it takes the place of every yes; null once it has. */
    val showRest: (() -> Unit)? = null,
)

/**
 * TalkBack's Actions menu for the approval card, so the answers need no hunting through the card: Allow, the wider
 * allows ([allowChoices], each in full), Deny, Deny with a reason, then Details. Mirrors the
 * buttons: no answers on a card that can't be answered, and Details reads as its button does.
 */
@Composable
internal fun approvalCardCustomActions(card: ApprovalCardA11yActions): List<CustomAccessibilityAction> {
    val choices = allowChoices(card.request, card.answerable).map { choice -> choice to allowChoiceLabel(choice, card.request).text }
    val denyReason = stringResource(R.string.ui_approval_deny_reason)
    val details = stringResource(if (card.detailsShown) R.string.ui_approval_hide_details else R.string.ui_approval_details)
    val rest = stringResource(R.string.ui_approval_show_rest)
    return buildList {
        if (card.answerable) {
            if (card.showRest != null) {
                add(CustomAccessibilityAction(rest) { card.showRest.invoke(); true })
            } else {
                add(CustomAccessibilityAction(card.allowLabel) { card.onAnswer(true); true })
                choices.forEach { (choice, label) -> add(CustomAccessibilityAction(label) { card.onRemember(choice); true }) }
            }
            add(CustomAccessibilityAction(card.denyLabel) { card.onAnswer(false); true })
            card.onDenyWithReason?.let { open -> add(CustomAccessibilityAction(denyReason) { open(); true }) }
        }
        add(CustomAccessibilityAction(details) { card.onDetails(); true })
    }
}
