package dev.locus.feature.activity

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.ChipFlow
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.accentFor
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.codeSpans
import dev.locus.core.designsystem.disclosureTurn
import dev.locus.core.designsystem.durationLabel
import dev.locus.core.designsystem.localizedToolLabel
import dev.locus.core.model.AuditEntry
import java.text.DateFormat
import java.util.Date

/** Runs longer than this show their latest calls first-come, with a row to show the rest. */
private const val RUN_PREVIEW = 40

private const val NO_BREAK = '\u00A0'

/** A row of a day's joined list: a run, and under an open one its calls and what to do with it. */
internal sealed interface DayRow {
    val run: Run
    val key: String

    data class Head(override val run: Run, val expanded: Boolean) : DayRow {
        override val key get() = run.key
    }

    data class Earlier(override val run: Run, val hidden: Int) : DayRow {
        override val key get() = "${run.key}:earlier"
    }

    data class Call(override val run: Run, val entry: AuditEntry) : DayRow {
        override val key get() = "${run.key}:${entry.id}"
    }

    data class Foot(override val run: Run) : DayRow {
        override val key get() = "${run.key}:footer"
    }
}

/**
 * [runs] as rows, each its own lazy item, so a run of hundreds of calls stays lazy. [expanded] runs show their calls,
 * the last [RUN_PREVIEW] of a long one until it's in [full], then where to go from it, if anywhere: [inChat], a deleted chat
 * has nowhere.
 */
internal fun dayRows(runs: List<Run>, expanded: Set<String>, full: Set<String>, inChat: Boolean = false): List<DayRow> = buildList {
    runs.forEach { run ->
        val open = run.key in expanded
        add(DayRow.Head(run, open))
        if (!open) return@forEach
        val hidden = if (run.key in full) 0 else (run.entries.size - RUN_PREVIEW).coerceAtLeast(0)
        if (hidden > 0) add(DayRow.Earlier(run, hidden))
        run.entries.drop(hidden).forEach { add(DayRow.Call(run, it)) }
        if (!inChat || run.chat.exists) add(DayRow.Foot(run))
    }
}

/** [rows] as the joined lists they make: an open run has one of its own, so its calls don't run into the next run. */
internal fun joinedGroups(rows: List<DayRow>): List<List<DayRow>> = rows.fold(mutableListOf<MutableList<DayRow>>()) { groups, row ->
    val afterClosed = (groups.lastOrNull()?.last() as? DayRow.Head)?.expanded == false
    val ownList = row is DayRow.Head && (row.expanded || !afterClosed)
    if (ownList) groups += mutableListOf(row) else groups.last() += row
    groups
}

/** What the rows of a run do. */
internal class RunActions(
    val toggle: (Run) -> Unit,
    val showAll: (Run) -> Unit,
    val open: (Run, AuditEntry) -> Unit,
    val viewChat: (Run) -> Unit,
    val openChat: (Run) -> Unit,
)

/** What the filters do. */
internal class FilterActions(
    val query: (String) -> Unit,
    val status: (StatusFilter?) -> Unit,
    val kind: (KindFilter?) -> Unit,
    val range: (TimeRange) -> Unit,
    val clearTask: () -> Unit,
)

@Composable
internal fun DayRowContent(row: DayRow, inChat: Boolean, actions: RunActions) = when (row) {
    is DayRow.Head -> RunRow(row.run, row.expanded, inChat) { actions.toggle(row.run) }
    is DayRow.Earlier -> TextButton(onClick = { actions.showAll(row.run) }, Modifier.fillMaxWidth()) {
        Text(pluralStringResource(R.plurals.activity_run_show_earlier, row.hidden, row.hidden))
    }
    is DayRow.Call -> CallRow(row.entry) { actions.open(row.run, row.entry) }
    is DayRow.Foot -> RunFoot(row.run, inChat, actions)
}

/** Where to go from an open run: everything in its chat, and the chat itself while there is one. */
@Composable
private fun RunFoot(run: Run, inChat: Boolean, actions: RunActions) {
    val all = ButtonSpec(stringResource(R.string.activity_run_view_all), { actions.viewChat(run) })
    val chat = ButtonSpec(stringResource(R.string.activity_run_open_chat), { actions.openChat(run) })
    val place = Modifier.fillMaxWidth().padding(Spacing.md)
    if (!inChat && run.chat.exists) {
        JoinedButtons(all, chat, place, mainWeight = 1f)
    } else {
        val only = if (inChat) chat else all
        MainButton(only.label, only.onClick, place, tonal = true)
    }
}

/** A run at a glance: which chat, when, how much, what it did last, and only the outcomes worth noticing. */
@Composable
private fun RunRow(run: Run, expanded: Boolean, inChat: Boolean, onToggle: () -> Unit) {
    val turn by animateFloatAsState(disclosureTurn(expanded), label = "chevron")
    val times = timeRange(LocalContext.current, run.start, run.end)
    val amounts = listOfNotNull(
        pluralStringResource(R.plurals.activity_run_actions, run.actions, run.actions),
        if (run.asked > 0) pluralStringResource(R.plurals.activity_run_approvals, run.asked, run.asked) else null,
    )
    // Each amount stays in one piece, so a line never ends in "1".
    val amount = amounts.joinToString(" · ") { it.replace(' ', NO_BREAK) }
    ListRow(
        title = if (inChat) times else run.chat.title.asString(),
        titleMaxLines = 2,
        subtitle = if (inChat) amount else stringResource(R.string.activity_detail_subtitle, times, amount),
        subtitleMaxLines = Int.MAX_VALUE,
        leading = {
            val p = run.chat.provider
            if (p != null) ProviderBadge(p.name, p.baseUrl, p.onDevice, size = IconSize.tile, model = p.model) else IconTile(LocusIcons.Chats)
        },
        trailing = {
            Icon(LocusIcons.Disclosure, contentDescription = stringResource(if (expanded) R.string.activity_run_collapse else R.string.activity_run_expand), tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(IconSize.medium).rotate(turn))
        },
        meta = { RunMeta(run, showLast = !expanded) },
        onClick = onToggle,
        strong = true,
    )
}

/** Under a run's title: what it did last, and what failed. */
@Composable
private fun RunMeta(run: Run, showLast: Boolean) = Column {
    if (showLast) {
        val e = run.latest
        SupportingText(
            codeSpans(stringResource(R.string.activity_run_last, localizedToolLabel(e.toolName, e.argumentsJson, done = !e.isError && !e.refused))),
            style = LocusType.rowSupporting,
            maxLines = 2,
        )
    }
    if (run.failed > 0) LocusChip(pluralStringResource(R.plurals.activity_run_failed, run.failed, run.failed), Modifier.padding(top = Spacing.xs), tone = Tone.Critical, icon = LocusIcons.Error)
}

/** One call in a run: what it did in full, when and how long, and only the outcomes worth noticing. */
@Composable
private fun CallRow(entry: AuditEntry, onClick: () -> Unit) {
    ListRow(
        title = codeSpans(localizedToolLabel(entry.toolName, entry.argumentsJson, done = !entry.isError && !entry.refused)),
        titleMaxLines = 2,
        subtitle = stringResource(R.string.activity_detail_subtitle, timeOf(entry.startedAt), durationLabel(entry.finishedAt - entry.startedAt).trim()),
        leading = { ShapedIcon(accentFor(entry.toolName).second, size = IconSize.tile) },
        meta = decisionPill(entry)?.let { (label, tone) -> { ChipFlow { LocusChip(stringResource(label), tone = tone) } } },
        onClick = onClick,
    )
}

private fun timeOf(millis: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(millis))

/** "2:31 – 2:44 PM", localised; a single time when the run took under a minute. */
private fun timeRange(context: Context, start: Long, end: Long): String =
    if (end - start < DateUtils.MINUTE_IN_MILLIS) timeOf(start)
    else DateUtils.formatDateRange(context, start, end, DateUtils.FORMAT_SHOW_TIME)
