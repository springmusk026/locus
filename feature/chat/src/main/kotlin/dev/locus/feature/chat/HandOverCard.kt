package dev.locus.feature.chat

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.browser.CodeEnd
import dev.locus.core.browser.CodeOffer
import dev.locus.core.browser.CodeStep
import dev.locus.core.browser.HandOver
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.PasswordField
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.color
import dev.locus.core.designsystem.directedBy
import dev.locus.core.designsystem.directionShown
import dev.locus.core.designsystem.rememberTypedSecret

/** The agent's words above a code field are cut after this many lines, so they can't push Locus's own out of sight; the browser shows them whole. */
private const val MESSAGE_LINES = 6

/**
 * "Your turn in the browser": the agent handed the page over and waits. When the page waits for a sign-in code and
 * Locus may take it (docs/design/browser.md, "A sign-in code, typed in the chat"), the card has a field for it; else it's
 * the plain card. In the chat [onOpen] opens the page; with [inNeedsYou] it opens the chat, and [byline] says which.
 */
@Composable
internal fun HandOverCard(handOver: HandOver, onOpen: () -> Unit, modifier: Modifier = Modifier, inNeedsYou: Boolean = false, byline: String? = null) {
    val code = handOver.code?.takeUnless { it is CodeStep.Ended && it.reason == CodeEnd.OPENED }
    if (code == null && byline == null) {
        val open = stringResource(if (inNeedsYou) R.string.chat_hand_over_open_chat else R.string.chat_screen_open)
        Banner(handOver.message, Tone.Caution, modifier, title = stringResource(R.string.chat_screen_browser_title)) { Button(onClick = onOpen) { Text(open) } }
        return
    }
    val openLabel = stringResource(if (inNeedsYou) R.string.chat_hand_over_open_chat else R.string.chat_hand_over_open_page)
    val caution = Tone.Caution.color()
    LocusCard(modifier, glow = caution, outline = caution.copy(alpha = Emphasis.toneOutline)) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Column {
                Text(stringResource(R.string.chat_screen_browser_title), Modifier.semantics { heading() }, style = LocusType.cardTitle)
                byline?.let { SupportingText(it, style = LocusType.rowSupporting, maxLines = 2) }
            }
            AgentWords(handOver.message)
            when (code) {
                is CodeStep.Offered -> CodeField(code.offer, openLabel, onOpen)
                is CodeStep.Filling -> Status(R.string.chat_hand_over_filling)
                is CodeStep.Ended -> Status(ended(code.reason))
                null -> Unit
            }
            if (code !is CodeStep.Offered) Actions { Button(onClick = onOpen) { Text(openLabel) } }
        }
    }
}

/** What the agent wrote, marked as its own: Locus's line about the site is never part of it. */
@Composable
private fun AgentWords(message: String) {
    if (message.isBlank()) return
    val shown = directionShown(message)
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        SupportingText(stringResource(R.string.chat_hand_over_agent_says))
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
    Actions {
        TextButton(onClick = onOpen) { Text(openLabel) }
        Button(onClick = fill, enabled = typed.isNotBlank()) { Text(stringResource(R.string.chat_hand_over_fill)) }
    }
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

@Composable
private fun Actions(buttons: @Composable () -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth().padding(top = Spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.End),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) { buttons() }
}

@StringRes
private fun ended(reason: CodeEnd): Int = when (reason) {
    CodeEnd.TIMED_OUT -> R.string.chat_hand_over_ended_time
    CodeEnd.FAILED -> R.string.chat_hand_over_ended_failed
    CodeEnd.CHANGED, CodeEnd.OPENED -> R.string.chat_hand_over_ended_changed
}
