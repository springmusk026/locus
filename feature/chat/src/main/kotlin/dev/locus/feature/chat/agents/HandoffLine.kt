package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.ExpandableRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.R

/** Where the chat went on, or where it goes on from with its note; each opens the other chat. */
@Composable
internal fun HandoffLine(item: ExternalItem.Handoff, agentName: String, onOpenChat: (String) -> Unit) {
    val place = when {
        item.machine == null -> stringResource(R.string.continue_on_place_phone)
        item.machine.orEmpty().isEmpty() -> stringResource(R.string.continue_on_old_computer)
        else -> item.machine.orEmpty()
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        val body = when {
            !item.from -> R.string.continue_on_to_body
            item.told == null -> R.string.continue_on_from_body
            else -> R.string.continue_on_from_body_told
        }
        val still = if (item.mayStillRun) stringResource(if (item.from) R.string.continue_on_from_may_run else R.string.continue_on_to_may_run, agentName, place) else null
        Banner(
            listOfNotNull(stringResource(body, agentName), still).joinToString("\n\n"),
            if (item.mayStillRun) Tone.Caution else Tone.Neutral,
            title = stringResource(if (item.from) R.string.continue_on_from_title else R.string.continue_on_to_title, place),
            actionsBelow = true,
        ) {
            TextButton(onClick = { onOpenChat(item.chatId) }) { Text(stringResource(if (item.from) R.string.continue_on_open_old else R.string.continue_on_open_new)) }
        }
        if (item.from) {
            ExpandableRow(
                stringResource(R.string.continue_on_note),
                stringResource(R.string.continue_on_note_for, agentName),
                LocusIcons.Note,
            ) { SelectionContainer { SupportingText(item.note, style = LocusType.rowSupporting) } }
        }
    }
}
