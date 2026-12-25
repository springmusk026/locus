package dev.locus.feature.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.runtime.key
import dev.locus.core.designsystem.DiffLineKind
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.diffLineKinds
import dev.locus.core.designsystem.diffWithoutFileHeaders
import dev.locus.core.designsystem.DiffLines
import dev.locus.core.designsystem.diffLines
import dev.locus.core.designsystem.leftToRight
import dev.locus.core.designsystem.rememberDiffCode
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.locus.core.agent.tools.ShellSnapshots
import dev.locus.core.data.repository.ShellNote
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.data.repository.UndoCheck
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.DiffLine
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.diff
import kotlinx.coroutines.launch

/** What the changes card can do; supplied by the chat screen's view model. */
class ChangeActions(
    val check: suspend (Long) -> UndoCheck = { UndoCheck(false) },
    val checkTurn: suspend (String) -> UndoCheck = { UndoCheck(false) },
    /** Undo the changes with these ids. */
    val undo: (List<Long>) -> Unit = {},
    /** Undo every change of the turn still standing. */
    val undoTurn: (String) -> Unit = {},
)

/** "Changed 3 files" / "Changed 1 file", counting what still stands. */
internal fun changesTitle(resources: Resources, files: List<TrackedChange>): String {
    val standing = files.count { !it.undone }
    if (standing == 0) return resources.getQuantityString(R.plurals.chat_changes_title_undone, files.size, files.size)
    return resources.getQuantityString(R.plurals.chat_changes_title, standing, standing)
}

/** A line count grouped as the phone's language groups digits: "12,601" in English, "12.601" in German. */
internal fun formatCount(n: Int, locale: java.util.Locale = java.util.Locale.getDefault()): String =
    java.text.NumberFormat.getIntegerInstance(locale).format(n)

/** "+12 −3", "+12", "−3": only the parts that aren't zero; null when nothing was added or removed. */
internal fun lineCounts(added: Int, removed: Int, locale: java.util.Locale = java.util.Locale.getDefault()): String? =
    listOfNotNull("+${formatCount(added, locale)}".takeIf { added > 0 }, "−${formatCount(removed, locale)}".takeIf { removed > 0 })
        .joinToString(" ").ifEmpty { null }

/**
 * What a row says about its change. A file the turn created reads "New · 121 lines" and one it deleted
 * "Deleted · 40 lines", never "+121 −0": the net diff of a new file only adds. A changed file shows the
 * counts that aren't zero ("+12 −3", "+12"). Folders and binary files have no lines to count. The chat
 * export says the same in English whatever the screen's language ([exportChangeSummary]).
 */
internal fun changeSummary(resources: Resources, change: TrackedChange): String = when {
    change.isDirectory -> resources.getString(
        when (change.kind) {
            TrackedChange.Kind.CREATED -> R.string.chat_changes_summary_new_folder
            TrackedChange.Kind.DELETED -> R.string.chat_changes_summary_folder_deleted
            TrackedChange.Kind.MODIFIED -> R.string.chat_changes_summary_folder
        },
    )
    change.binary -> resources.getString(
        when (change.kind) {
            TrackedChange.Kind.CREATED -> R.string.chat_changes_summary_new_binary
            TrackedChange.Kind.DELETED -> R.string.chat_changes_summary_binary_deleted
            TrackedChange.Kind.MODIFIED -> R.string.chat_changes_summary_binary_changed
        },
    )
    change.kind == TrackedChange.Kind.CREATED ->
        if (change.added > 0) {
            resources.getQuantityString(R.plurals.chat_changes_summary_new_lines, change.added, formatCount(change.added))
        } else {
            resources.getString(R.string.chat_changes_summary_new_empty)
        }
    change.kind == TrackedChange.Kind.DELETED ->
        if (change.removed > 0) {
            resources.getQuantityString(R.plurals.chat_changes_summary_deleted_lines, change.removed, formatCount(change.removed))
        } else {
            resources.getString(R.string.chat_changes_summary_deleted)
        }
    else -> lineCounts(change.added, change.removed)?.let(resources::leftToRight) ?: resources.getString(R.string.chat_changes_summary_none)
}

/**
 * The summary's phrases after the line counts: how many files are new or deleted (["1 new file",
 * "1 deleted"]), counting what still stands; empty when none are. Each is drawn as one unbreakable unit.
 */
internal fun changesTotalsParts(resources: Resources, files: List<TrackedChange>): List<String> {
    val standing = files.filter { !it.undone }
    val created = standing.count { it.kind == TrackedChange.Kind.CREATED }
    val deleted = standing.count { it.kind == TrackedChange.Kind.DELETED }
    return listOfNotNull(
        created.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_changes_totals_new, it, formatCount(it)) },
        deleted.takeIf { it > 0 }?.let { resources.getString(R.string.chat_changes_totals_deleted, formatCount(it)) },
    )
}

/**
 * Each of a file's edits in this turn, oldest first, for the expanded card: "Edit 1 · +124",
 * "Edit 2 · +11 −14". Tool edits are numbered; a change found between them (a command, the user) is
 * "Changed outside the file tools", since it has no counts of its own.
 */
internal fun editLines(resources: Resources, change: TrackedChange): List<String> {
    var n = 0
    return change.edits.map { edit ->
        if (edit.outside) {
            resources.getString(R.string.chat_changes_edit_line_outside)
        } else {
            n++
            val counts = if (edit.binary) {
                resources.getString(R.string.chat_changes_edit_line_binary)
            } else {
                lineCounts(edit.added, edit.removed)?.let(resources::leftToRight) ?: resources.getString(R.string.chat_changes_edit_line_none)
            }
            resources.getString(R.string.chat_changes_edit_line, n, counts)
        }
    }
}

/** The lines still-standing changes add and remove, for the summary row: (added, removed). */
internal fun changesTotals(files: List<TrackedChange>): Pair<Int, Int> =
    files.filter { !it.undone }.let { standing -> standing.sumOf { it.added } to standing.sumOf { it.removed } }

/** "Edited 4 times"; null for a file changed once. */
internal fun editCountLabel(resources: Resources, change: TrackedChange): String? =
    change.editCount.takeIf { it > 1 }?.let { resources.getQuantityString(R.plurals.chat_changes_edited_times, it, it) }

/** "By a command" for a file a shell command changed (docs/design/shell-snapshots.md); null otherwise. */
internal fun byCommandLabel(resources: Resources, change: TrackedChange): String? =
    resources.getString(R.string.chat_changes_by_command).takeIf { change.byCommand }

/**
 * One line per reason a command's changes weren't tracked in this turn, in the order they first happened:
 * "A command's changes weren't tracked: the project has more than 5,000 files.", with how many commands
 * when more than one. Limits are [ShellSnapshots.Limits]' defaults, the ones the tracker uses.
 */
internal fun shellNoteLines(context: android.content.Context, notes: List<ShellNote>): List<String> {
    val resources = context.resources
    val limits = ShellSnapshots.Limits()
    return notes.groupBy { it.reason }.map { (reason, group) ->
        val text = when (reason) {
            ShellSnapshots.SkipReason.TOO_MANY_FILES -> resources.getString(R.string.chat_changes_skip_too_many_files, formatCount(limits.maxFiles))
            ShellSnapshots.SkipReason.TOO_LARGE -> resources.getString(R.string.chat_changes_skip_too_large, android.text.format.Formatter.formatShortFileSize(context, limits.maxBytes))
            ShellSnapshots.SkipReason.TOO_SLOW -> resources.getString(R.string.chat_changes_skip_too_slow, formatCount((limits.maxMillis / 1000).toInt()))
            ShellSnapshots.SkipReason.TOO_MANY_CHANGES -> resources.getString(R.string.chat_changes_skip_too_many_changes, formatCount(limits.maxChanges))
            ShellSnapshots.SkipReason.BUSY -> resources.getString(R.string.chat_changes_skip_busy)
            ShellSnapshots.SkipReason.FAILED -> resources.getString(R.string.chat_changes_skip_failed)
        }
        if (group.size > 1) text + " · " + resources.getQuantityString(R.plurals.chat_changes_skip_times, group.size, group.size) else text
    }
}

/**
 * The files a turn changed, under the turn, as a compact list in the design of a reply's files
 * (docs/design/unified-agent-chats.md, "Files in a reply"): a header ("Changed 11 files", Undo all, and
 * "+865 −282 · 1 new file" under it), then a row per file ([ChangeFileRow]: type icon, name, "Modified ·
 * +12 −3 · …/src/checkout"). More than four files show the first three and "Show all"; whether it's open
 * survives scrolling away and rotation. A row's tap opens its diff and edit history, with Undo there; its
 * ⋮ (or a long press) holds Open file, Undo and Copy path. Every undo asks first, and says when the file
 * changed since the agent left it.
 */
@Composable
internal fun ChangesCard(item: ChatItem.Changes, actions: ChangeActions, modifier: Modifier = Modifier) {
    if (item.files.isEmpty()) return UntrackedCard(item.notes, modifier)
    var open by rememberSaveable(item.key) { mutableStateOf<Long?>(null) }
    // Remembered per card, scrolled away and back and rotated included.
    var all by rememberSaveable(item.key + ":all") { mutableStateOf(false) }
    var confirm by remember(item.key) { mutableStateOf<Confirm?>(null) }
    val scope = rememberCoroutineScope()
    val standing = item.files.filter { !it.undone && it.canUndo }
    val openFile = LocalOpenWorkspaceFile.current
    val copyPath = rememberCopyPath()
    val askUndo = { change: TrackedChange -> scope.launch { confirm = Confirm(change.id, change.path, actions.check(change.id)) }; Unit }

    // A still render (preview, screenshot) shows the settled card, not the first frame of its growth.
    val still = androidx.compose.ui.platform.LocalInspectionMode.current
    LocusCard(modifier.fillMaxWidth().then(if (still) Modifier else Modifier.animateContentSize()), contentPadding = PaddingValues(0.dp)) {
        ChangesHeader(item.files, undoAll = standing.size > 1) {
            scope.launch { confirm = Confirm(null, "", actions.checkTurn(item.turnId), count = standing.size) }
        }
        shownFiles(item.files, all).forEachIndexed { i, change ->
            // Keyed by the change: a row's menu stays with it when rows above it come or go.
            key(change.id) {
                if (i > 0) GroupDivider(inset = Spacing.md + IconSize.tile + Spacing.md)
                ChangeFileRow(change, changeMenu(change, openFile, onUndo = { askUndo(change) }, copyPath), onClick = { open = change.id })
            }
        }
        if (collapsible(item.files.size)) {
            GroupDivider(inset = 0.dp)
            ShowAllRow(all, item.files.size, onToggle = { all = !all })
        }
        // Commands of this turn whose changes weren't tracked: so the card never reads as complete when it isn't.
        if (item.notes.isNotEmpty()) {
            GroupDivider(inset = Spacing.md)
            ShellNoteLines(item.notes, Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm))
        }
    }

    val shown = item.files.firstOrNull { it.id == open }
    if (shown != null) {
        DiffSheet(
            shown,
            actions = actions,
            onDismiss = { open = null },
            onUndo = { askUndo(shown) },
        )
    }
    confirm?.let { c ->
        UndoSheet(
            c,
            onDismiss = { confirm = null },
            // Blocked: the diff is still there to read, and to put back by hand.
            onViewDiff = {
                confirm = null
                open = c.id ?: item.files.firstOrNull { !it.undone }?.id
            },
            onConfirm = {
                if (c.id == null) actions.undoTurn(item.turnId) else actions.undo(listOf(c.id))
                confirm = null
                open = null
            },
        )
    }
}

/**
 * A turn whose commands ran in a project with "Snapshot before shell commands" on, but whose changes
 * weren't tracked (the folder too large, too slow to read…) and no file tool changed anything: says so,
 * so the missing card doesn't read as "nothing changed".
 */
@Composable
private fun UntrackedCard(notes: List<ShellNote>, modifier: Modifier = Modifier) {
    LocusCard(modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Text(stringResource(R.string.chat_changes_untracked_title), style = LocusType.cardTitle)
            ShellNoteLines(notes)
        }
    }
}

@Composable
private fun ShellNoteLines(notes: List<ShellNote>, modifier: Modifier = Modifier) {
    val context = androidx.compose.ui.platform.LocalContext.current
    // Recomputed with the language: LocalResources changes with it.
    val lines = remember(notes, LocalResources.current) { shellNoteLines(context, notes) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        lines.forEach { line -> SupportingText(line, style = LocusType.rowSupporting) }
    }
}

/** What to do when undo can't run: read the diff and put the lines back, by hand or by asking Locus. */
internal fun undoBlockedNextStep(single: Boolean): UiText =
    UiText.Res(if (single) R.string.chat_changes_blocked_file else R.string.chat_changes_blocked_files)

/** An undo waiting for the user: one change ([id]) or the whole turn (null), with what [check] found. */
private class Confirm(val id: Long?, val what: String, val check: UndoCheck, val count: Int = 0)

/**
 * The card's header: "Changed 11 files" (a heading, for TalkBack's heading navigation) with Undo all
 * when more than one change can still be undone, then the totals on a line of their own, the card's
 * full width, so neither squeezes the other at a large font: only the counts that aren't zero, then how
 * many files are new or deleted, each part kept together.
 */
@Composable
private fun ChangesHeader(files: List<TrackedChange>, undoAll: Boolean, onUndoAll: () -> Unit) {
    val resources = LocalResources.current
    val title = changesTitle(resources, files)
    val (added, removed) = changesTotals(files)
    val totalsParts = changesTotalsParts(resources, files)
    val hasTotals = added > 0 || removed > 0 || totalsParts.isNotEmpty()
    val addedDescription = pluralStringResource(R.plurals.chat_changes_lines_added, added, formatCount(added))
    val removedDescription = stringResource(R.string.chat_changes_lines_removed, formatCount(removed))
    Column(Modifier.fillMaxWidth().padding(bottom = if (hasTotals) Spacing.sm else Spacing.xxs)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget).padding(start = Spacing.md, end = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title,
                Modifier.weight(1f).padding(vertical = Spacing.sm).semantics {
                    heading()
                    contentDescription = (
                        listOfNotNull(title, addedDescription.takeIf { added > 0 }, removedDescription.takeIf { removed > 0 }) + totalsParts
                        ).joinToString(", ")
                },
                style = LocusType.cardTitle,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (undoAll) TextButton(onClick = onUndoAll) { Text(stringResource(R.string.chat_changes_undo_all)) }
        }
        if (hasTotals) {
            // Read with the title: one stop for TalkBack.
            Text(
                countsText(added, removed, totalsParts),
                Modifier.fillMaxWidth().padding(horizontal = Spacing.md).clearAndSetSemantics {},
                style = LocusType.mono,
            )
        }
    }
}

/**
 * "+12,601 −11,015 · 1 new file · 1 deleted": the counts that aren't zero in the diff colours, then
 * [notes] in the supporting colour. One text in which each part is one unit (no-break spaces inside a
 * phrase, and "·" kept with the part after it), so a line only ever breaks between parts.
 */
@Composable
private fun countsText(added: Int, removed: Int, notes: List<String>): AnnotatedString {
    val resources = LocalResources.current
    val colors = Locus.diff
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    return buildAnnotatedString {
        if (added > 0) withStyle(SpanStyle(color = colors.added)) { append(resources.leftToRight("+${formatCount(added)}")) }
        if (removed > 0) {
            if (length > 0) append(" ")
            withStyle(SpanStyle(color = colors.removed)) { append(resources.leftToRight("−${formatCount(removed)}")) }
        }
        notes.forEach { note ->
            withStyle(SpanStyle(color = muted)) { append((if (length > 0) " · " else "") + unbreakable(note)) }
        }
    }
}

/** [text] with its spaces made no-break, so it wraps as one unit. */
internal fun unbreakable(text: String): String = text.replace(' ', ' ')


/**
 * A diff's lines without the `---`/`+++` file header (the sheet's title already names the file), each with its
 * kind. Only the file header goes: a removed `-- comment` (SQL, Lua) starts with `--- ` too, and stays a
 * removed line ([diffLineKinds]).
 */
internal fun diffBody(diff: String?): List<Pair<String, DiffLineKind>> {
    val body = diffWithoutFileHeaders(diff?.lines()?.dropLastWhile { it.isEmpty() }.orEmpty())
    return body.zip(diffLineKinds(body))
}

/** [diffBody] ready for the sheet: each line's kind and its old and new numbers ([diffLines]). */
internal fun diffSheetLines(diff: String?): DiffLines =
    diffLines(diffWithoutFileHeaders(diff?.lines()?.dropLastWhile { it.isEmpty() }.orEmpty()))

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

/** "write_file" → "Wrote the file", a command → "Changed by a command or you". */
internal fun editLabel(resources: Resources, edit: dev.locus.core.data.repository.FileEdit): String = resources.getString(
    when {
        edit.outside -> R.string.chat_changes_edit_label_outside
        else -> when (edit.toolName) {
            "write_file" -> R.string.chat_changes_edit_label_wrote
            "edit_file", "multi_edit" -> R.string.chat_changes_edit_label_edited
            "delete_path" -> R.string.chat_changes_edit_label_deleted
            "move_path" -> R.string.chat_changes_edit_label_moved
            "copy_path" -> R.string.chat_changes_edit_label_copied
            "make_directory" -> R.string.chat_changes_edit_label_created
            ShellSnapshots.TOOL -> R.string.chat_changes_edit_label_command
            dev.locus.core.model.GitTools.RESTORE_FILE -> R.string.chat_changes_edit_label_restored
            else -> R.string.chat_changes_edit_label_changed
        }
    },
)

/**
 * The change as a unified diff (the net change for the turn), then each edit to the file in this turn
 * in order with its time, the tool that made it and its own diff (a tap opens it). Undo in the header
 * while it can be undone.
 */
@Composable
private fun DiffSheet(change: TrackedChange, actions: ChangeActions, onDismiss: () -> Unit, onUndo: () -> Unit) {
    val lines = remember(change.diff) { diffSheetLines(change.diff) }
    val code = rememberDiffCode(lines, change.path, ChatDiffHighlighter)
    var openEdits by rememberSaveable(change.id) { mutableStateOf(emptySet<Int>()) }
    // Changed since the agent's last edit (a command, the user, a later turn): no per-edit detail for that.
    val changedSince by produceState(false, change.id, change.updatedAt) {
        value = !change.undone && runCatching { actions.check(change.id).changedSince }.getOrDefault(false)
    }
    val clock = remember { java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT) }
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
        val note = when {
            change.undone -> stringResource(R.string.chat_changes_you_undid)
            !change.canUndo && change.beforeInSnapshot -> stringResource(R.string.chat_changes_cannot_undo_snapshot)
            !change.canUndo -> stringResource(R.string.chat_changes_cannot_undo)
            else -> null
        }
        if (note != null) SupportingText(note, style = LocusType.rowSupporting)
        // Long lines wrap: on a phone that beats scrolling sideways line by line. As tall as the sheet
        // allows, then it scrolls.
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
            item(key = "net") { SupportingText(stringResource(R.string.chat_changes_net), style = LocusType.chip) }
            when {
                change.isDirectory -> item { SupportingText(stringResource(R.string.chat_changes_folder), style = LocusType.rowSupporting) }
                change.binary -> item { SupportingText(stringResource(R.string.chat_changes_binary), style = LocusType.rowSupporting) }
                lines.size == 0 -> item {
                    SupportingText(
                        stringResource(if (change.diff == null) R.string.chat_changes_too_large else R.string.chat_changes_no_lines),
                        style = LocusType.rowSupporting,
                    )
                }
                else -> items(lines.size) { i ->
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
            item(key = "history") {
                Text(
                    when {
                        change.edits.isEmpty() -> stringResource(R.string.chat_changes_history)
                        change.editCount <= 1 -> stringResource(R.string.chat_changes_history_once)
                        else -> pluralStringResource(R.plurals.chat_changes_history_times, change.editCount, change.editCount)
                    },
                    Modifier.padding(top = Spacing.md),
                    style = LocusType.cardTitle,
                )
            }
            if (change.edits.isEmpty()) {
                item {
                    SupportingText(
                        stringResource(R.string.chat_changes_no_history),
                        style = LocusType.rowSupporting,
                    )
                }
            }
            change.edits.forEachIndexed { i, edit ->
                item(key = "edit:$i") {
                    val open = i in openEdits
                    val canOpen = !edit.outside && edit.diff != null
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget)
                                .then(
                                    if (canOpen) Modifier.clickable(role = Role.Button, onClickLabel = stringResource(if (open) R.string.chat_changes_hide_edit else R.string.chat_changes_show_edit)) {
                                        openEdits = if (open) openEdits - i else openEdits + i
                                    } else Modifier,
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SupportingText(clock.format(java.util.Date(edit.at)), Modifier.padding(end = Spacing.sm), style = LocusType.mono)
                            Column(Modifier.weight(1f)) {
                                Text(editLabel(resources, edit), style = LocusType.rowSupporting, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                // Mono for the line counts only; a sentence reads in the supporting role.
                                val counts = !edit.outside && !edit.binary
                                SupportingText(
                                    when {
                                        edit.outside -> stringResource(R.string.chat_changes_edit_outside)
                                        edit.binary -> stringResource(R.string.chat_changes_edit_binary)
                                        edit.diff == null && (edit.added > 0 || edit.removed > 0) -> stringResource(R.string.chat_changes_edit_too_large, resources.leftToRight(lineCounts(edit.added, edit.removed).orEmpty()))
                                        else -> lineCounts(edit.added, edit.removed)?.let(resources::leftToRight) ?: stringResource(R.string.chat_changes_edit_none)
                                    },
                                    style = if (counts) LocusType.mono else LocusType.supporting,
                                )
                            }
                            if (canOpen) {
                                Icon(
                                    LocusIcons.Disclosure,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.outline,
                                    modifier = Modifier.size(IconSize.small).rotate(if (open) 270f else 90f),
                                )
                            }
                        }
                        if (open) {
                            val editLines = remember(edit.diff) { diffSheetLines(edit.diff) }
                            SheetDiffLines(editLines, change.path, Modifier.clip(MaterialTheme.shapes.small).background(MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill)))
                        }
                    }
                }
            }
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

/** Confirms an undo: what goes back, where the current version goes, and a warning when it changed since. */
@Composable
private fun UndoSheet(confirm: Confirm, onDismiss: () -> Unit, onConfirm: () -> Unit, onViewDiff: () -> Unit) {
    val blocked = confirm.check.blocked
    // One file: its name in the title, where it lives under it, so a large font cuts neither.
    val single = confirm.id != null
    val folder = if (single) confirm.what.substringBeforeLast('/', "").ifEmpty { null } else null
    LocusSheet(
        title = if (single) stringResource(R.string.chat_changes_undo_title_file, confirm.what.substringAfterLast('/')) else pluralStringResource(R.plurals.chat_changes_undo_title_turn, confirm.count, confirm.count),
        subtitle = folder,
        action = stringResource(if (blocked == null) R.string.chat_changes_undo else R.string.chat_changes_view_diff),
        actionTone = if (blocked == null) Tone.Critical else Tone.Brand,
        onAction = if (blocked == null) onConfirm else onViewDiff,
        onDismiss = onDismiss,
    ) {
        if (blocked != null) {
            // Why, then what still works: the diff shows every line that changed.
            Text(blocked, style = LocusType.rowSupporting)
            SupportingText(undoBlockedNextStep(single).asString(), style = LocusType.rowSupporting)
            return@LocusSheet
        }
        SupportingText(
            stringResource(if (confirm.id == null) R.string.chat_changes_undo_body_turn else R.string.chat_changes_undo_body_file),
            style = LocusType.rowSupporting,
        )
        if (confirm.check.changedSince) {
            Banner(
                text = stringResource(R.string.chat_changes_changed_since_body),
                tone = Tone.Caution,
                title = stringResource(R.string.chat_changes_changed_since_title),
                actionsBelow = true,
            )
        }
    }
}
