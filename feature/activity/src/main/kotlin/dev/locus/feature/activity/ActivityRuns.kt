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
import dev.locus.core.designsystem.AccentTile
import dev.locus.core.designsystem.AccentTileStack
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.ChipFlow
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ProviderBadge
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
 * the last [RUN_PREVIEW] of a long one until it's in [full].
 */
internal fun dayRows(runs: List<Run>, expanded: Set<String>, full: Set<String>): List<DayRow> = buildList {
    runs.forEach { run ->
        val open = run.key in expanded
        add(DayRow.Head(run, open))
        if (!open) return@forEach
        val hidden = if (run.key in full) 0 else (run.entries.size - RUN_PREVIEW).coerceAtLeast(0)
        if (hidden > 0) add(DayRow.Earlier(run, hidden))
        run.entries.drop(hidden).forEach { add(DayRow.Call(run, it)) }
        add(DayRow.Foot(run))
    }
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
    // An ActionRow, so the two buttons wrap at 200% font instead of squeezing "Open chat" to a letter a line.
    is DayRow.Foot -> ActionRow(Modifier.padding(vertical = Spacing.xs)) {
        if (!inChat) TextButton(onClick = { actions.viewChat(row.run) }) { Text(stringResource(R.string.activity_run_view_all)) }
        if (row.run.chat.exists) TextButton(onClick = { actions.openChat(row.run) }) { Text(stringResource(R.string.activity_run_open_chat)) }
    }
}

/** A run at a glance: which chat, when, how much, what it did last, and only the outcomes worth noticing. */
@Composable
private fun RunRow(run: Run, expanded: Boolean, inChat: Boolean, onToggle: () -> Unit) {
    val turn by animateFloatAsState(disclosureTurn(expanded), label = "chevron")
    val times = timeRange(LocalContext.current, run.start, run.end)
    val amount = pluralStringResource(R.plurals.activity_run_actions, run.actions, run.actions)
    ListRow(
        title = if (inChat) times else run.chat.title.asString(),
        titleMaxLines = 2,
        subtitle = if (inChat) amount else stringResource(R.string.activity_detail_subtitle, times, amount),
        subtitleMaxLines = 2,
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

/** Under a run's title: what it did last, the kinds of tools it used, and what failed or was asked. */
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
    ChipFlow(Modifier.padding(top = Spacing.xs)) {
        AccentTileStack(run.accents.take(MAX_KINDS).map { it to accentIcon(it) })
        if (run.failed > 0) LocusChip(pluralStringResource(R.plurals.activity_run_failed, run.failed, run.failed), tone = Tone.Critical, icon = LocusIcons.Error)
        if (run.asked > 0) LocusChip(pluralStringResource(R.plurals.activity_run_approvals, run.asked, run.asked))
    }
}

/** As many kinds of tools as a run's row shows, most used first. */
private const val MAX_KINDS = 4

/** One call in a run: what it did in full, when and how long, and only the outcomes worth noticing. */
@Composable
private fun CallRow(entry: AuditEntry, onClick: () -> Unit) {
    val (accent, icon) = accentFor(entry.toolName)
    ListRow(
        title = codeSpans(localizedToolLabel(entry.toolName, entry.argumentsJson, done = !entry.isError && !entry.refused)),
        titleMaxLines = 2,
        subtitle = stringResource(R.string.activity_detail_subtitle, timeOf(entry.startedAt), durationLabel(entry.finishedAt - entry.startedAt).trim()),
        leading = { AccentTile(accent, icon, size = IconSize.tileSmall) },
        meta = decisionPill(entry)?.let { (label, tone) -> { ChipFlow { LocusChip(stringResource(label), tone = tone) } } },
        onClick = onClick,
    )
}

private fun timeOf(millis: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(millis))

/** "2:31 – 2:44 PM", localised; a single time when the run took under a minute. */
private fun timeRange(context: Context, start: Long, end: Long): String =
    if (end - start < DateUtils.MINUTE_IN_MILLIS) timeOf(start)
    else DateUtils.formatDateRange(context, start, end, DateUtils.FORMAT_SHOW_TIME)
