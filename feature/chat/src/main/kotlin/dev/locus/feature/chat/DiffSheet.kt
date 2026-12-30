package dev.locus.feature.chat

import java.util.Date
import androidx.compose.ui.unit.dp
import dev.locus.core.ui.largeFont
import java.text.DateFormat
import dev.locus.core.data.repository.FileEdit
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListScope
import dev.locus.core.designsystem.FileTypeIcon
import androidx.compose.ui.draw.alpha
import androidx.compose.material3.IconButton
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.produceState
import androidx.compose.ui.draw.rotate
import android.content.res.Resources
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.key
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.DiffLines
import dev.locus.core.designsystem.leftToRight
import dev.locus.core.designsystem.rememberDiffCode
import dev.locus.core.designsystem.Sizes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.DiffLine
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone

/**
 * The change as a unified diff (the net change for the turn), then each edit to the file in this turn
 * in order with its time, the tool that made it and its own diff (a tap opens it). Undo in the header
 * while it can be undone; under it, the file's place among the turn's [files] with the next one a tap away.
 */
@Composable
internal fun DiffSheet(
    change: TrackedChange,
    files: List<TrackedChange>,
    menu: List<FileMenuItem>,
    actions: ChangeActions,
    onShow: (TrackedChange) -> Unit,
    onDismiss: () -> Unit,
    onUndo: () -> Unit,
) {
    val lines = remember(change.diff) { diffSheetLines(change.diff) }
    val code = rememberDiffCode(lines, change.path, ChatDiffHighlighter)
    // Changed since the agent's last edit (a command, the user, a later turn): no per-edit detail for that.
    val changedSince by produceState(false, change.id, change.updatedAt) {
        value = !change.undone && runCatching { actions.check(change.id).changedSince }.getOrDefault(false)
    }
    val resources = LocalResources.current
    LocusSheet(
        title = change.path.substringAfterLast('/'),
        subtitle = listOfNotNull(
            change.path.substringBeforeLast('/', "").ifEmpty { null },
            changeSummary(resources, change),
            editCountLabel(resources, change),
            byCommandLabel(resources, change),
        ).joinToString(" · "),
        action = if (!change.undone && change.canUndo) stringResource(R.string.chat_changes_undo) else null,
        onAction = onUndo,
        onDismiss = onDismiss,
        scrollable = false,
    ) {
        ReviewBar(change, files, menu, onShow)
        undoNote(change)?.let { SupportingText(stringResource(it), style = LocusType.rowSupporting) }
        // Long lines wrap: on a phone that beats scrolling sideways line by line. As tall as the sheet
        // allows, then it scrolls.
        // Another file starts at its top, with its edits folded.
        key(change.id) {
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                item(key = "net") { SupportingText(stringResource(R.string.chat_changes_net), style = LocusType.chip) }
                netChange(change, lines, code)
                item(key = "history") { HistoryTitle(change) }
                if (change.edits.isEmpty()) item { SupportingText(stringResource(R.string.chat_changes_no_history), style = LocusType.rowSupporting) }
                itemsIndexed(change.edits, key = { i, _ -> "edit:$i" }) { _, edit -> EditRow(edit, change.path) }
                if (changedSince) {
                    item(key = "since") {
                        // Not an edit with a time: the file's state now, so it reads as a note under the history.
                        Banner(
                            text = stringResource(R.string.chat_changes_since_body),
                            tone = Tone.Caution,
                            title = stringResource(R.string.chat_changes_since_title),
                            modifier = Modifier.padding(top = Spacing.sm),
                        )
                    }
                }
            }
        }
    }
}

/** Why there's no Undo; null while there is. */
private fun undoNote(change: TrackedChange): Int? = when {
    change.undone -> R.string.chat_changes_you_undid
    change.canUndo -> null
    change.beforeInSnapshot -> R.string.chat_changes_cannot_undo_snapshot
    else -> R.string.chat_changes_cannot_undo
}

/** What the turn changed in the file, line by line, or why there are no lines to show. */
private fun LazyListScope.netChange(change: TrackedChange, lines: DiffLines, code: List<AnnotatedString?>) {
    val none = when {
        change.isDirectory -> R.string.chat_changes_folder
        change.binary -> R.string.chat_changes_binary
        lines.size > 0 -> null
        change.diff == null -> R.string.chat_changes_too_large
        else -> R.string.chat_changes_no_lines
    }
    if (none != null) {
        item { SupportingText(stringResource(none), style = LocusType.rowSupporting) }
        return
    }
    items(lines.size) { i ->
        DiffLine(
            lines.lines[i],
            Modifier.background(MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill)),
            kind = lines.kinds[i],
            numbers = lines.numbers[i],
            digits = lines.digits,
            code = code.getOrNull(i),
        )
    }
}

@Composable
private fun HistoryTitle(change: TrackedChange) = Text(
    when {
        change.edits.isEmpty() -> stringResource(R.string.chat_changes_history)
        change.editCount <= 1 -> stringResource(R.string.chat_changes_history_once)
        else -> pluralStringResource(R.plurals.chat_changes_history_times, change.editCount, change.editCount)
    },
    Modifier.padding(top = Spacing.md),
    style = LocusType.cardTitle,
)

/** One edit of the file: its time, what made it and its counts; a tap opens its own diff. */
@Composable
private fun EditRow(edit: FileEdit, path: String) {
    var open by rememberSaveable { mutableStateOf(false) }
    val canOpen = !edit.outside && edit.diff != null
    val clock = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    val showHide = stringResource(if (open) R.string.chat_changes_hide_edit else R.string.chat_changes_show_edit)
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget)
                .then(if (canOpen) Modifier.clickable(role = Role.Button, onClickLabel = showHide) { open = !open } else Modifier),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SupportingText(clock.format(Date(edit.at)), Modifier.padding(end = Spacing.sm), style = LocusType.mono)
            Column(Modifier.weight(1f)) {
                Text(editLabel(LocalResources.current, edit), style = LocusType.rowSupporting, maxLines = 2, overflow = TextOverflow.Ellipsis)
                // Mono for the line counts only; a sentence reads in the supporting role.
                SupportingText(editDetail(LocalResources.current, edit), style = if (edit.outside || edit.binary) LocusType.supporting else LocusType.mono)
            }
            if (canOpen) {
                Icon(
                    LocusIcons.Disclosure,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.size(IconSize.small).rotate(if (open) FILES_CHEVRON_UP else FILES_CHEVRON_DOWN),
                )
            }
        }
        if (open) {
            val lines = remember(edit.diff) { diffSheetLines(edit.diff) }
            SheetDiffLines(lines, path, Modifier.clip(MaterialTheme.shapes.small).background(MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill)))
        }
    }
}

private fun editDetail(resources: Resources, edit: FileEdit): String {
    val counts = lineCounts(edit.added, edit.removed)?.let(resources::leftToRight)
    return when {
        edit.outside -> resources.getString(R.string.chat_changes_edit_outside)
        edit.binary -> resources.getString(R.string.chat_changes_edit_binary)
        counts == null -> resources.getString(R.string.chat_changes_edit_none)
        edit.diff == null -> resources.getString(R.string.chat_changes_edit_too_large, counts)
        else -> counts
    }
}

/** A diff's lines in the sheet: numbered, and in the chat's code colours ([ChatDiffHighlighter]) for a language it knows. */
@Composable
private fun SheetDiffLines(diff: DiffLines, path: String, modifier: Modifier = Modifier) {
    val code = rememberDiffCode(diff, path, ChatDiffHighlighter)
    Column(modifier.fillMaxWidth()) {
        diff.lines.forEachIndexed { i, line ->
            DiffLine(line, kind = diff.kinds[i], numbers = diff.numbers[i], digits = diff.digits, code = code.getOrNull(i))
        }
    }
}

/** Which of the turn's files this is, what they add up to, the ones before and after it, and the file's menu. */
@Composable
private fun ReviewBar(change: TrackedChange, files: List<TrackedChange>, menu: List<FileMenuItem>, onShow: (TrackedChange) -> Unit) {
    val resources = LocalResources.current
    val at = files.indexOfFirst { it.id == change.id }
    val name = change.path.substringAfterLast('/')
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val icon = !largeFont()
        if (icon) FileTypeIcon(name, change.isDirectory, modifier = Modifier.alpha(if (changeOnDisk(change)) 1f else Emphasis.disabled), size = IconSize.tile)
        Column(Modifier.weight(1f).padding(start = if (icon) Spacing.md else 0.dp, end = Spacing.sm)) {
            if (files.size > 1) {
                val (added, removed) = changesTotals(files)
                Text(stringResource(R.string.chat_review_position, at + 1, files.size), style = LocusType.rowSupporting)
                countsText(added, removed, emptyList()).takeIf { it.isNotEmpty() }?.let { SupportingText(resources.allFiles(it)) }
                changesTotalsParts(resources, files).takeIf { it.isNotEmpty() }?.let { SupportingText(it.joinToString(" · ")) }
            }
        }
        if (files.size > 1) {
            IconButton(onClick = { onShow(files[at - 1]) }, enabled = at > 0) { Icon(LocusIcons.ChevronLeft, contentDescription = stringResource(R.string.chat_review_previous)) }
            IconButton(onClick = { onShow(files[at + 1]) }, enabled = at < files.lastIndex) { Icon(LocusIcons.ChevronRight, contentDescription = stringResource(R.string.chat_review_next)) }
        }
        FileMenuButton(name, menu)
    }
}

/** "All files: +42 −5", the counts keeping their colours. */
private fun Resources.allFiles(counts: AnnotatedString): AnnotatedString {
    val (before, after) = getString(R.string.chat_review_all_files, COUNTS_PLACE).split(COUNTS_PLACE)
    return buildAnnotatedString { append(before); append(counts); append(after) }
}

private const val COUNTS_PLACE = "\u0000"
