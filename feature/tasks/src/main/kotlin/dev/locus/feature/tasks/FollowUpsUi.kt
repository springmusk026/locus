package dev.locus.feature.tasks

import android.text.format.DateFormat
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.tasks.WaitingFollowUp
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.joinedItems

/**
 * The follow-ups the agent set in chats (docs/design/scheduled-runs.md, "Follow-ups"), still to come, each with its
 * chat, its time and Cancel; a tap opens the chat. Nothing is shown when there are none, and nothing of a locked chat.
 */
internal fun LazyListScope.followUpsSection(followUps: List<WaitingFollowUp>, clock: RunClock, onOpen: (WaitingFollowUp) -> Unit, onCancel: (WaitingFollowUp) -> Unit) {
    if (followUps.isEmpty()) return
    heading(R.string.tasks_follow_ups_title)
    joinedItems(followUps, key = ::followUpKey) { f ->
        val title = if (f.chatTitle == null) stringResource(R.string.tasks_follow_ups_locked) else f.followUp.reason
        ListRow(
            title = title,
            subtitle = followUpSubtitle(f, clock),
            titleMaxLines = 3,
            subtitleMaxLines = 3,
            strong = true,
            onClick = { onOpen(f) },
            trailing = {
                IconButton(onClick = { onCancel(f) }) { Icon(LocusIcons.Close, contentDescription = stringResource(R.string.tasks_follow_ups_cancel, title)) }
            },
        )
    }
    item(key = NOTE_KEY) { SectionNote(stringResource(R.string.tasks_follow_ups_note), Modifier.padding(top = Spacing.sm)) }
}

/** "Parcel tracking · Tomorrow 09:00 · in 14 h". */
@Composable
private fun followUpSubtitle(f: WaitingFollowUp, clock: RunClock): String {
    val due = dueWords(LocalResources.current, f.followUp.at, clock.now, clock.zone, DateFormat.is24HourFormat(LocalContext.current))
    return (listOfNotNull(f.chatTitle) + due).joinToString(" · ")
}

private fun followUpKey(f: WaitingFollowUp) = "follow-up-${f.followUp.id}"

private const val NOTE_KEY = "follow-ups-note"

/** The keys of [followUpsSection]'s items. */
internal fun followUpKeys(followUps: List<WaitingFollowUp>): List<String> =
    if (followUps.isEmpty()) emptyList() else listOf(headingKey(R.string.tasks_follow_ups_title)) + followUps.map(::followUpKey) + NOTE_KEY
