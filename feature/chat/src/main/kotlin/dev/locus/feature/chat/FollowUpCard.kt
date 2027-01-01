package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.locus.core.designsystem.ChatSizes
import dev.locus.core.designsystem.DateSkeleton
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusPill
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.directedBy
import dev.locus.core.designsystem.formatDateTime
import dev.locus.core.model.FollowUp
import dev.locus.core.model.FollowUpState
import java.time.ZoneId

/**
 * The card under a turn that set a follow-up: what it looks at, when, where it stands, and Cancel while it waits. The
 * reason is plain text the agent wrote. One this phone doesn't know (a restored or imported chat) says that nothing is planned.
 */
@Composable
internal fun FollowUpCard(item: ChatItem.FollowUpSet, modifier: Modifier = Modifier) {
    val actions = LocalFollowUps.current
    val plan = actions.plans[item.id]
    val words = wordsFor(plan?.state)
    val cancel = actions.cancel?.takeIf { plan?.waiting == true }
    LocusCard(modifier.fillMaxWidth().widthIn(max = ChatSizes.mediaCard), contentPadding = PaddingValues(0.dp)) {
        Column(Modifier.semantics(mergeDescendants = true) {}) {
            Header(item.reason, plan, words)
            SupportingText(
                stringResource(words.note),
                Modifier.padding(horizontal = Spacing.md).padding(top = Spacing.sm, bottom = if (cancel == null) Spacing.md else 0.dp),
            )
        }
        if (cancel != null && plan != null) {
            TextButton(onClick = { cancel(plan.id) }, Modifier.padding(Spacing.xs)) { Text(stringResource(R.string.chat_follow_up_cancel)) }
        }
    }
}

@Composable
private fun Header(reason: String, plan: FollowUp?, words: FollowUpWords) {
    val large = LocalDensity.current.fontScale >= LARGE_FONT
    val pill = stringResource(words.pill)
    Row(Modifier.fillMaxWidth().padding(start = Spacing.md, end = Spacing.md, top = Spacing.md), verticalAlignment = Alignment.CenterVertically) {
        IconTile(LocusIcons.Clock, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f).padding(start = Spacing.md, end = if (large) 0.dp else Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
            Text(reason, style = LocusType.rowTitle.directedBy(reason), maxLines = 3, overflow = TextOverflow.Ellipsis)
            SupportingText(plan?.let { stringResource(R.string.chat_follow_up_kind, timeOf(it)) } ?: stringResource(R.string.chat_follow_up_kind_unknown), maxLines = 2)
            if (large) Box(Modifier.padding(top = Spacing.xxs)) { StatusPill(pill, words.tone) }
        }
        if (!large) StatusPill(pill, words.tone)
    }
}

/** "Tue, 10 Nov, 09:00", in the app's language and on the phone's clock. */
@Composable
private fun timeOf(plan: FollowUp): String {
    val is24 = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    return formatDateTime(plan.at, DateSkeleton.WEEKDAY_DAY_MONTH_TIME, LocalResources.current.configuration.locales[0], ZoneId.systemDefault(), is24)
}

/** A reply as the screen shows it: a follow-up's that only said there's nothing new wrote a marker for Locus, which says it in the app's language. */
@Composable
internal fun ChatItem.Assistant.shown(): ChatItem.Assistant = if (nothingNew) copy(text = stringResource(R.string.chat_follow_up_no_news_note)) else this

private class FollowUpWords(val pill: Int, val note: Int, val tone: Tone)

private fun wordsFor(state: FollowUpState?) = when (state) {
    FollowUpState.WAITING -> FollowUpWords(R.string.chat_follow_up_planned, R.string.chat_follow_up_planned_note, Tone.Live)
    FollowUpState.RUNNING -> FollowUpWords(R.string.chat_follow_up_running, R.string.chat_follow_up_running_note, Tone.Live)
    FollowUpState.DONE -> FollowUpWords(R.string.chat_follow_up_done, R.string.chat_follow_up_done_note, Tone.Neutral)
    FollowUpState.NO_NEWS -> FollowUpWords(R.string.chat_follow_up_no_news, R.string.chat_follow_up_no_news_note, Tone.Neutral)
    FollowUpState.FAILED -> FollowUpWords(R.string.chat_follow_up_failed, R.string.chat_follow_up_failed_note, Tone.Critical)
    FollowUpState.CANCELLED -> FollowUpWords(R.string.chat_follow_up_cancelled, R.string.chat_follow_up_cancelled_note, Tone.Neutral)
    FollowUpState.MISSED -> FollowUpWords(R.string.chat_follow_up_missed, R.string.chat_follow_up_missed_note, Tone.Caution)
    FollowUpState.SKIPPED -> FollowUpWords(R.string.chat_follow_up_skipped, R.string.chat_follow_up_skipped_note, Tone.Neutral)
    null -> FollowUpWords(R.string.chat_follow_up_unknown, R.string.chat_follow_up_unknown_note, Tone.Neutral)
}

private const val LARGE_FONT = 1.5f
