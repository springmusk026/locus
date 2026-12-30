package dev.locus.feature.chat

import dev.locus.core.ui.largeFont
import dev.locus.core.designsystem.Spacing
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.padding
import android.content.res.Resources
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.diff
import dev.locus.core.designsystem.leftToRight
import dev.locus.core.designsystem.relativeTime
import dev.locus.core.model.ConnectedFolders

/**
 * What a turn did to a file, as its row's tag says it: made it, changed it, deleted it, moved or copied
 * it there, moved it away, or the user undid it.
 */
internal enum class ChangeTag { NEW, MODIFIED, DELETED, MOVED, MOVED_AWAY, COPIED, UNDONE }

/**
 * The tag for [change]. A move is recorded as the file made at its new path and deleted at the old one
 * (docs/design/rewind.md), so the tool tells a move or copy from a new or deleted file: the turn's first
 * edit for a file that appeared (what made it), its last for one that went (what took it away; it may
 * have been edited before it moved).
 */
internal fun changeTag(change: TrackedChange): ChangeTag {
    if (change.undone) return ChangeTag.UNDONE
    val tools = change.edits.filter { !it.outside }
    return when (change.kind) {
        TrackedChange.Kind.CREATED -> when (tools.firstOrNull()?.toolName) {
            MOVE -> ChangeTag.MOVED
            COPY -> ChangeTag.COPIED
            else -> ChangeTag.NEW
        }
        TrackedChange.Kind.DELETED -> if (tools.lastOrNull()?.toolName == MOVE) ChangeTag.MOVED_AWAY else ChangeTag.DELETED
        TrackedChange.Kind.MODIFIED -> ChangeTag.MODIFIED
    }
}

/**
 * A change row's quiet line, in parts: the [tag], then either line [counts] (added, removed; drawn as
 * "+12 −3" in the diff colours, only the parts that aren't zero) or [words] ("Binary", "Folder", "No
 * line changes"), then the short [folder] ("…/data/backup"). Never the whole path.
 */
internal data class ChangeRowText(val tag: ChangeTag, val counts: Pair<Int, Int>?, val words: String?, val folder: String?)

internal fun changeRowText(resources: Resources, change: TrackedChange): ChangeRowText {
    val tag = changeTag(change)
    val words = kindWords(resources, change).takeIf { tag != ChangeTag.UNDONE }
    // A moved or copied file's net counts are the whole file, never the edit: left off (its edits are in the sheet).
    val moved = tag == ChangeTag.MOVED || tag == ChangeTag.MOVED_AWAY || tag == ChangeTag.COPIED
    val counts = (change.added to change.removed).takeIf {
        tag != ChangeTag.UNDONE && !moved && words == null && (change.added > 0 || change.removed > 0)
    }
    val none = resources.getString(R.string.chat_changes_summary_none).takeIf { tag == ChangeTag.MODIFIED && words == null && counts == null }
    return ChangeRowText(tag, counts, words ?: none, shortFolder(change.path))
}

/** "Folder" or "Binary" for a change with no lines to count; null for a text file. */
private fun kindWords(resources: Resources, change: TrackedChange): String? = when {
    change.isDirectory -> resources.getString(R.string.chat_changes_tag_folder)
    change.binary -> resources.getString(R.string.chat_changes_tag_binary)
    else -> null
}

internal fun changeTagLabel(resources: Resources, tag: ChangeTag): String = resources.getString(
    when (tag) {
        ChangeTag.NEW -> R.string.chat_changes_tag_new
        ChangeTag.MODIFIED -> R.string.chat_changes_tag_modified
        ChangeTag.DELETED -> R.string.chat_changes_tag_deleted
        ChangeTag.MOVED -> R.string.chat_changes_tag_moved
        ChangeTag.MOVED_AWAY -> R.string.chat_changes_tag_moved_away
        ChangeTag.COPIED -> R.string.chat_changes_tag_copied
        ChangeTag.UNDONE -> R.string.chat_changes_undone
    },
)

/**
 * What TalkBack reads for a change row, but its time: "payment.ts, Modified, 12 lines added, 3 removed,
 * in …/src/checkout, Edited 2 times, By a command", then each edit when there was more than one. The
 * whole path is a tap away (Copy path), as in a reply's file list.
 */
internal fun changeRowLabel(resources: Resources, change: TrackedChange): String {
    val text = changeRowText(resources, change)
    val counts = text.counts?.let { (added, removed) ->
        listOfNotNull(
            resources.getQuantityString(R.plurals.chat_changes_lines_added, added, formatCount(added)).takeIf { added > 0 },
            resources.getString(R.string.chat_changes_lines_removed, formatCount(removed)).takeIf { removed > 0 },
        )
    }.orEmpty()
    val edits = if (change.edits.size > 1 && !change.undone) editLines(resources, change) else emptyList()
    return (
        listOf(change.path.substringAfterLast('/'), changeTagLabel(resources, text.tag)) + counts +
            listOfNotNull(
                text.words,
                text.folder?.let { resources.getString(R.string.chat_files_in_folder, it) },
                editCountLabel(resources, change).takeIf { !change.undone },
                byCommandLabel(resources, change),
            ) + edits
        ).joinToString(", ")
}

/** Whether the file is at its path now: a deleted file isn't, nor a new one the user undid. */
internal fun changeOnDisk(change: TrackedChange): Boolean =
    if (change.undone) change.kind != TrackedChange.Kind.CREATED else change.kind != TrackedChange.Kind.DELETED

/** A path in a connected folder (`folders/<name>/…`): only the file tools reach it, not the Workspace's viewer. */
internal fun inConnectedFolder(path: String): Boolean = path.trimStart('/').substringBefore('/') == ConnectedFolders.PREFIX

/** Whether the Workspace's viewer can show it: a file at its path now, not a folder, not in a connected folder. */
private fun opensInViewer(change: TrackedChange): Boolean = changeOnDisk(change) && !change.isDirectory && !inConnectedFolder(change.path)

/**
 * A changed file's menu (and TalkBack's actions for its row): Open file in Locus's viewer while it's
 * there ([onOpen] null where there's no viewer), Undo while it can be undone, and Copy path, which
 * every change has. The diff is the row's tap.
 */
@Composable
internal fun changeMenu(change: TrackedChange, onOpen: ((String) -> Unit)?, onUndo: () -> Unit, copyPath: (String) -> Unit): List<FileMenuItem> {
    val open = stringResource(R.string.chat_changes_open_file)
    val undo = stringResource(R.string.chat_changes_undo)
    val copy = stringResource(R.string.chat_files_copy_path)
    return buildList {
        if (onOpen != null && opensInViewer(change)) add(FileMenuItem(open) { onOpen(change.path) })
        if (!change.undone && change.canUndo) add(FileMenuItem(undo, onUndo))
        add(FileMenuItem(copy) { copyPath(change.path) })
    }
}

/**
 * One file a turn changed: its name (struck through once undone), one quiet line with its folder and what isn't the usual
 * case ("New · garden-app/src/checkout"), and its lines at the end ("+2 −2"). At a large font the lines join the quiet
 * one, so the name keeps the width. A tap opens its diff and history; a long press holds [items], as the diff's ⋮ does.
 */
@Composable
internal fun ChangeFileRow(change: TrackedChange, items: List<FileMenuItem>, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val resources = LocalResources.current
    val name = change.path.substringAfterLast('/')
    val time = change.updatedAt.takeIf { it > 0 }?.let { relativeTime(it) }
    val label = listOfNotNull(changeRowLabel(resources, change), time?.let { stringResource(R.string.chat_changes_last_changed, it) }).joinToString(", ")
    val text = changeRowText(resources, change)
    val counts = text.counts?.let { (added, removed) -> countsText(added, removed, emptyList()) }
    val large = largeFont()
    FileListRow(
        name = name,
        subtitle = changeSubtitle(text, counts.takeIf { large }),
        label = label,
        items = items,
        onClick = onClick,
        clickLabel = stringResource(R.string.chat_changes_show_diff),
        modifier = modifier,
        // Undone reads from the strike-through and the "Undone" tag, not from faint text alone.
        nameStyle = if (change.undone) LocusType.rowTitleStrong.copy(textDecoration = TextDecoration.LineThrough, color = MaterialTheme.colorScheme.onSurfaceVariant) else LocusType.rowTitleStrong,
        trailing = { if (counts != null && !large) Text(counts, Modifier.padding(start = Spacing.md), style = LocusType.mono) },
    )
}

/** "New · garden-app/src/checkout": a changed file is the usual case, so only another tag is said, or a file with no folder's. */
@Composable
private fun changeSubtitle(text: ChangeRowText, counts: AnnotatedString?): AnnotatedString {
    val resources = LocalResources.current
    val colors = Locus.diff
    val tagColor = when (text.tag) {
        ChangeTag.NEW -> colors.added
        ChangeTag.DELETED, ChangeTag.MOVED_AWAY -> colors.removed
        ChangeTag.MODIFIED, ChangeTag.MOVED, ChangeTag.COPIED, ChangeTag.UNDONE -> Color.Unspecified
    }
    val quiet = text.tag == ChangeTag.MODIFIED && (text.words != null || text.folder != null)
    // Each part keeps together at a large font: a line breaks only between parts.
    val parts = listOfNotNull(
        AnnotatedString(unbreakable(changeTagLabel(resources, text.tag)), SpanStyle(color = tagColor)).takeIf { !quiet },
        counts,
        text.words?.let { AnnotatedString(unbreakable(it)) },
        text.folder?.let { AnnotatedString(resources.leftToRight(it)) },
    )
    return buildAnnotatedString {
        parts.forEachIndexed { i, part ->
            if (i > 0) append(SEPARATOR)
            append(part)
        }
    }
}

private const val SEPARATOR = " · "
private const val MOVE = "move_path"
private const val COPY = "copy_path"
