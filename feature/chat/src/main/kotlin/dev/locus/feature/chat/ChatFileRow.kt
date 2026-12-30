package dev.locus.feature.chat

import androidx.compose.ui.unit.dp
import dev.locus.core.designsystem.directedBy
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import dev.locus.core.agent.tools.SendFile
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.FileTypeIcon
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One file in a reply's list: its icon (or a picture's thumbnail), its name, and one quiet line with the
 * folder it's in and its size, never the whole path. A tap opens it; the ⋮ (or a long press) holds the
 * rest ([fileMenu]). TalkBack reads the row as one item, with the menu's actions as its custom actions.
 * A file that isn't there opens its menu instead, where Copy path still is.
 */
@Composable
internal fun ChatFileRow(file: ChatFile, items: List<FileMenuItem>, onOpen: () -> Unit, modifier: Modifier = Modifier, thumbnail: Boolean = true) {
    FileListRow(
        name = file.name,
        subtitle = fileSubtitle(file),
        label = fileRowLabel(file),
        items = items,
        // A file that isn't there has nothing to open: a tap opens its menu.
        onClick = onOpen.takeIf { file.ready },
        clickLabel = stringResource(R.string.chat_sentfile_open_named, file.name),
        modifier = modifier,
        // Nothing to do yet (a saved file still being looked up has no menu): no action to announce.
        enabled = file.ready || items.isNotEmpty(),
    ) { FileLeading(file, thumbnail) }
}

/**
 * The row both file lists share (a reply's files, [ChatFileRow]; a turn's changes, `ChangeFileRow`):
 * [leading] (the type's icon), the [name] on one line cut in the middle so the extension shows, one
 * quiet [subtitle] line, and a ⋮ with [items]. A tap runs [onClick] ([clickLabel] for TalkBack), or
 * opens the menu when there's none; a long press opens the menu. TalkBack reads the row as one stop:
 * [label], the tap, and the menu's items as its custom actions. At a large font the name and its line
 * wrap to two lines rather than being cut to a few letters.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FileListRow(
    name: String,
    subtitle: AnnotatedString,
    label: String,
    items: List<FileMenuItem>,
    onClick: (() -> Unit)?,
    clickLabel: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    nameStyle: TextStyle = LocusType.rowTitle,
    /** Shown in [subtitle]'s place when it fits on one line (the whole folder). */
    roomySubtitle: AnnotatedString = subtitle,
    /** At the row's end in place of the ⋮, whose menu then opens with a long press alone. */
    trailing: (@Composable () -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
) {
    var menu by remember { mutableStateOf(false) }
    val lines = if (dev.locus.core.ui.largeFont()) 2 else 1
    val more = stringResource(R.string.chat_sentfile_more, name)
    Row(
        modifier.fillMaxWidth().heightIn(min = Sizes.row)
            .combinedClickable(
                enabled = enabled,
                onClickLabel = if (onClick != null) clickLabel else more,
                onLongClickLabel = more,
                onLongClick = { menu = true }.takeIf { items.isNotEmpty() },
                onClick = { if (onClick != null) onClick() else if (items.isNotEmpty()) menu = true },
            )
            // One stop for TalkBack: the row's label, the tap on a double tap, the menu's actions as custom actions.
            .clearAndSetSemantics {
                contentDescription = label
                customActions = items.map { item -> CustomAccessibilityAction(item.label) { item.run(); true } }
            }
            .padding(start = if (leading == null) Spacing.lg else Spacing.md, end = if (trailing == null) Spacing.xs else Spacing.lg, top = Spacing.sm, bottom = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f).padding(start = if (leading == null) 0.dp else Spacing.md)) {
            // On one line, cut in the middle, so the extension (what kind of file it is) always shows.
            Text(name, style = nameStyle.directedBy(name), maxLines = lines, overflow = if (lines == 1) TextOverflow.MiddleEllipsis else TextOverflow.Ellipsis)
            RoomyOrShort(roomySubtitle, subtitle, lines)
        }
        Box {
            when {
                trailing != null -> trailing()
                items.isNotEmpty() -> MoreButton(more) { menu = true }
            }
            FileMenu(menu, items, onDismiss = { menu = false })
        }
    }
}

/** [roomy] when it fits on one line, else [short] on up to [lines]. Chosen while measuring, so a row never changes after it's drawn. */
@Composable
internal fun RoomyOrShort(roomy: AnnotatedString, short: AnnotatedString, lines: Int) {
    if (roomy == short) return SupportingText(short, style = LocusType.rowSupporting, maxLines = lines)
    Layout(
        content = {
            SupportingText(roomy, style = LocusType.rowSupporting, maxLines = 1)
            SupportingText(short, style = LocusType.rowSupporting, maxLines = lines)
        },
    ) { (whole, cut), constraints ->
        val fits = whole.maxIntrinsicWidth(constraints.maxHeight) <= constraints.maxWidth
        val shown = (if (fits) whole else cut).measure(constraints)
        layout(shown.width, shown.height) { shown.placeRelative(0, 0) }
    }
}

@Composable
private fun MoreButton(description: String, onClick: () -> Unit) =
    IconButton(onClick = onClick) { Icon(LocusIcons.More, contentDescription = description, tint = MaterialTheme.colorScheme.onSurfaceVariant) }

@Composable
private fun FileMenu(open: Boolean, items: List<FileMenuItem>, onDismiss: () -> Unit) {
    DropdownMenu(expanded = open, onDismissRequest = onDismiss) {
        items.forEach { item -> DropdownMenuItem(text = { Text(item.label) }, onClick = { onDismiss(); item.run() }) }
    }
}

/** The ⋮ with [items] on its own, for a sheet about the file [name]. */
@Composable
internal fun FileMenuButton(name: String, items: List<FileMenuItem>) {
    var open by remember { mutableStateOf(false) }
    Box {
        MoreButton(stringResource(R.string.chat_sentfile_more, name)) { open = true }
        FileMenu(open, items, onDismiss = { open = false })
    }
}

/**
 * The menu for [file]: Open with another app (when Open stays in Locus), Share, Save, the preview of a page
 * ([onPreview], when there is one), and Copy path, which every file has, there or not.
 */
@Composable
internal fun fileMenu(file: ChatFile, actions: FileActions, preview: Boolean?, onPreview: () -> Unit): List<FileMenuItem> {
    val info = file.info?.takeIf { file.ready }
    val openWith = stringResource(R.string.chat_sentfile_open_with)
    val share = stringResource(R.string.chat_sentfile_share)
    val save = stringResource(R.string.chat_files_save)
    val previewLabel = stringResource(if (preview == true) R.string.chat_files_hide_preview else R.string.chat_files_show_preview)
    val copy = stringResource(R.string.chat_files_copy_path)
    return buildList {
        if (info != null) {
            if (actions.opensInApp(info)) add(FileMenuItem(openWith) { actions.openWith(info) })
            add(FileMenuItem(share) { actions.share(info) })
            add(FileMenuItem(save) { actions.save(info) })
            if (preview != null) add(FileMenuItem(previewLabel, onPreview))
        }
        if (file.path.isNotEmpty()) add(FileMenuItem(copy) { actions.copyPath(file.path) })
    }
}

/**
 * The thumbnail of a picture on the phone ([thumbnail] false: the picture already shows large above), the
 * file type's icon otherwise; faded for a file that isn't there.
 */
@Composable
private fun FileLeading(file: ChatFile, thumbnail: Boolean) {
    val thumb = rememberThumb(file.info?.takeIf { file.image && thumbnail }, THUMB_PX)
    if (thumb != null) {
        Image(thumb, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(IconSize.tile).clip(MaterialTheme.shapes.small))
    } else {
        val faded = file.status != ChatFile.Status.READY && file.status != ChatFile.Status.LOOKING
        FileTypeIcon(file.name, isDirectory = false, modifier = Modifier.alpha(if (faded) Emphasis.disabled else 1f), size = IconSize.tile)
    }
}

/** A picture, decoded small off the main thread (at once in previews and screenshots); null for anything else. */
@Composable
internal fun rememberThumb(info: SentFileInfo?, target: Int): ImageBitmap? {
    val still = LocalInspectionMode.current
    val thumb by produceState(if (still && info != null) decodeThumb(info.absolutePath, target) else null, info?.absolutePath, info?.size) {
        if (!still && info != null) value = withContext(Dispatchers.IO) { decodeThumb(info.absolutePath, target) }
    }
    return thumb
}

/**
 * The line under the name: "Changed · 4.6 KB · …/data/backup", the agent's note in place of the folder
 * when it gave one, or what's wrong ("Not found · …/backup").
 */
@Composable
private fun fileSubtitle(file: ChatFile): AnnotatedString {
    val changed = stringResource(R.string.chat_files_changed)
    val accent = MaterialTheme.colorScheme.primary
    val parts = subtitleParts(file)
    return buildAnnotatedString {
        if (file.changed) withStyle(SpanStyle(color = accent)) { append(changed) }
        parts.forEach { append(if (length > 0) " · " else ""); append(it) }
    }
}

@Composable
private fun subtitleParts(file: ChatFile): List<String> {
    val where = file.note ?: shortFolder(file.path)
    return when (file.status) {
        // The size first: when the line is too long, the folder is what's cut.
        ChatFile.Status.READY -> listOfNotNull(file.info?.let { SendFile.readableSize(it.size) }, where)
        ChatFile.Status.GONE -> listOf(stringResource(R.string.chat_sentfile_gone))
        ChatFile.Status.MISSING -> listOfNotNull(stringResource(R.string.chat_files_not_found), where)
        ChatFile.Status.REMOTE -> listOfNotNull(stringResource(R.string.chat_files_remote), where)
        ChatFile.Status.LOOKING -> listOf(stringResource(R.string.external_file_looking))
    }
}

/**
 * What TalkBack reads for a row: "BackupValidation.kt, 4.6 KB, in …/data/backup, changed". A file that
 * can't be opened here (not found, on the SSH machine) is read with its whole path, as that's all there is.
 */
@Composable
private fun fileRowLabel(file: ChatFile): String {
    val whole = file.status == ChatFile.Status.MISSING || file.status == ChatFile.Status.REMOTE
    val folder = (if (whole) file.path.ifEmpty { null } else shortFolder(file.path))?.let { stringResource(R.string.chat_files_in_folder, it) }
    val changed = stringResource(R.string.chat_files_changed).takeIf { file.changed }
    val state = when (file.status) {
        ChatFile.Status.READY -> file.info?.let { SendFile.readableSize(it.size) }
        ChatFile.Status.GONE -> stringResource(R.string.chat_sentfile_gone)
        ChatFile.Status.MISSING -> stringResource(R.string.chat_files_not_found)
        ChatFile.Status.REMOTE -> stringResource(R.string.chat_files_remote)
        ChatFile.Status.LOOKING -> stringResource(R.string.external_file_looking)
    }
    return listOfNotNull(file.name, state, file.note ?: folder, changed).joinToString(", ")
}

/** A row's thumbnail is 36dp: 128 px covers it at the densest screens. */
private const val THUMB_PX = 128
