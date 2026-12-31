package dev.locus.feature.chat

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.browser.CodeEnd
import dev.locus.core.browser.CodeOffer
import dev.locus.core.browser.CodeStep
import dev.locus.core.browser.HandOver
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.PasswordField
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.directedBy
import dev.locus.core.designsystem.directionShown
import dev.locus.core.designsystem.rememberTypedSecret

/** The agent's words above a code field are cut after this many lines, so they can't push Locus's own out of sight; the browser shows them whole. */
private const val MESSAGE_LINES = 6

/**
 * "Your turn in the browser": the agent handed the page over and waits. When the page waits for a sign-in code and
 * Locus may take it (docs/design/browser.md, "A sign-in code, typed in the chat"), the card has a field for it; else it only
 * opens the page. In the chat [onOpen] opens the page; with [inNeedsYou] it opens the chat, and [byline] says which.
 */
@Composable
internal fun HandOverCard(
    handOver: HandOver,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    inNeedsYou: Boolean = false,
    byline: String? = null,
    index: Int = 0,
    count: Int = 1,
) {
    val code = handOver.code?.takeUnless { it is CodeStep.Ended && it.reason == CodeEnd.OPENED }
    val openLabel = stringResource(if (inNeedsYou) R.string.chat_hand_over_open_chat else R.string.chat_hand_over_open_page)
    StateSurface(Tone.Caution, modifier, index, count) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            StateHeader(stringResource(R.string.chat_screen_browser_title), Tone.Caution, below = byline, icon = LocusIcons.Globe)
            AgentWords(handOver.message, marked = code != null || byline != null)
            when (code) {
                is CodeStep.Offered -> CodeField(code.offer, openLabel, onOpen)
                is CodeStep.Filling -> Status(R.string.chat_hand_over_filling)
                is CodeStep.Ended -> Status(ended(code.reason))
                null -> Unit
            }
            if (code !is CodeStep.Offered) MainButton(openLabel, onOpen, Modifier.fillMaxWidth())
        }
    }
}

/** What the agent wrote, [marked] as its own where Locus says something too: its line about the site is never part of it. */
@Composable
private fun AgentWords(message: String, marked: Boolean) {
    if (message.isBlank()) return
    val shown = directionShown(message)
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        if (marked) SupportingText(stringResource(R.string.chat_hand_over_agent_says))
        Text(shown, style = LocusType.rowSupporting.directedBy(shown), maxLines = MESSAGE_LINES, overflow = TextOverflow.Ellipsis)
    }
}

/** The field, under the exact address its code goes to. What's typed is kept in memory only and leaves with the offer. */
@Composable
private fun CodeField(offer: CodeOffer, openLabel: String, onOpen: () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
    var typed by rememberTypedSecret("sign-in-code:${offer.id}")
    var refused by remember(offer.id) { mutableStateOf(false) }
    val fill = {
        refused = !offer.give(typed)
        if (!refused) typed = ""
    }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        Text(stringResource(R.string.chat_hand_over_goes_to), style = LocusType.rowSupporting)
        // Whole, however long: the site is what the user decides on.
        Text(offer.origin, style = LocusType.code.copy(textDirection = TextDirection.Ltr))
        SupportingText(stringResource(R.string.chat_hand_over_never_seen))
    }
    PasswordField(
        typed,
        { typed = it; refused = false },
        stringResource(R.string.chat_hand_over_code_label),
        isError = refused,
        imeAction = ImeAction.Done,
        keyboardActions = KeyboardActions(onDone = { fill() }),
        // Nothing fills or saves it: a suggestion wouldn't know which site the code goes to.
        autofill = false,
    )
    if (refused) Status(R.string.chat_hand_over_not_a_code, error = true)
    JoinedButtons(
        quiet = ButtonSpec(openLabel, onOpen),
        main = ButtonSpec(stringResource(R.string.chat_hand_over_fill), fill, enabled = typed.isNotBlank()),
    )
}

/** A line TalkBack reads when it appears. */
@Composable
private fun Status(@StringRes text: Int, error: Boolean = false) {
    Text(
        stringResource(text),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = LocusType.rowSupporting,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@StringRes
private fun ended(reason: CodeEnd): Int = when (reason) {
    CodeEnd.TIMED_OUT -> R.string.chat_hand_over_ended_time
    CodeEnd.FAILED -> R.string.chat_hand_over_ended_failed
    CodeEnd.CHANGED, CodeEnd.OPENED -> R.string.chat_hand_over_ended_changed
}
