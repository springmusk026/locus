package dev.locus.feature.chat

import dev.locus.core.designsystem.JoinedPiece
import dev.locus.core.designsystem.SupportingText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.layout.Layout
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import dev.locus.core.designsystem.ChatSizes
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.markdown.artifact.Artifact
import dev.locus.core.markdown.artifact.ArtifactCard
import dev.locus.core.markdown.artifact.artifactKindForFile
import dev.locus.core.markdown.artifact.withinArtifactCap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The files a reply hands over or names, as one block (docs/design/unified-agent-chats.md, "Files in a
 * reply"): a heading with the count, then a compact row per file ([ChatFileRow]), joined as one list.
 * A long list shows its first [FILES_SHOWN] and a "Show all" row; whether it's open survives scrolling
 * away and rotation ([groupKey]). A lone picture also shows itself large above its row, and a lone page
 * (`.html`, `.svg`) its live preview below; in a longer list a page's preview is in its row's menu.
 * In a step's card, pass [onCard]: the rows then take a shade that shows on it, as [ChoiceRow]'s choices do.
 */
@Composable
internal fun ChatFilesGroup(files: List<ChatFile>, groupKey: String, modifier: Modifier = Modifier, onCard: Boolean = false) {
    if (files.isEmpty()) return
    val color = if (onCard) MaterialTheme.colorScheme.secondaryContainer else Locus.colors.card
    val actions = rememberFileActions()
    var expanded by rememberSaveable(groupKey) { mutableStateOf(false) }
    val single = files.singleOrNull()
    // A still render (preview, screenshot) shows the settled list, not the first frame of its growth.
    val still = LocalInspectionMode.current
    Column(modifier.fillMaxWidth().widthIn(max = ChatSizes.mediaCard).then(if (still) Modifier else Modifier.animateContentSize())) {
        if (single == null) FilesHeader(files)
        val large = single != null && single.image
        val shown = shownFiles(files, expanded)
        val folds = collapsible(files.size)
        val pieces = shown.size + if (folds) 1 else 0
        shown.forEachIndexed { i, file ->
            // Keyed by the file: a row's menu and preview stay with it when rows above it come or go.
            key(file.key) {
                JoinedPiece(i, pieces, color = color) {
                    Column {
                        if (large) single.info?.let { LargePicture(it, onOpen = { actions.open(it) }) }
                        FileWithPreview(file, actions, previewFirst = single != null, thumbnail = !large)
                    }
                }
            }
        }
        if (folds) JoinedPiece(shown.size, pieces, color = color) { ShowAllRow(expanded, files.size, onToggle = { expanded = !expanded }) }
    }
}

/** "6 files", and "· 2 changed" when the agent changed some of them. A heading, for TalkBack's heading navigation. */
@Composable
private fun FilesHeader(files: List<ChatFile>) {
    val changed = files.count { it.changed }
    val title = listOfNotNull(
        pluralStringResource(R.plurals.chat_files_count, files.size, files.size),
        changed.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.chat_files_changed_count, it, it) },
    ).joinToString(" · ")
    Text(
        title,
        Modifier.fillMaxWidth().padding(start = Spacing.md, end = Spacing.md, bottom = Spacing.sm).semantics { heading() },
        style = LocusType.cardTitle,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

/** "Show all 6 files" / "Show fewer files": the whole row is the button. The changes card folds with it too. */
@Composable
internal fun ShowAllRow(expanded: Boolean, count: Int, inset: Dp = Spacing.md, onToggle: () -> Unit) {
    val label = if (expanded) stringResource(R.string.chat_files_show_fewer) else pluralStringResource(R.plurals.chat_files_show_all, count, count)
    Row(
        Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget)
            .clickable(role = Role.Button, onClick = onToggle)
            .padding(horizontal = inset, vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), style = LocusType.label, color = MaterialTheme.colorScheme.primary)
        Icon(
            LocusIcons.Disclosure,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(IconSize.small).rotate(if (expanded) FILES_CHEVRON_UP else FILES_CHEVRON_DOWN),
        )
    }
}

/**
 * A row, and under it a page's live preview while it's shown: by default while it's the only file
 * ([previewFirst]), so a list that grows folds it back into the menu; once toggled, as the user left it.
 */
@Composable
private fun FileWithPreview(file: ChatFile, actions: FileActions, previewFirst: Boolean, thumbnail: Boolean) {
    val info = file.info?.takeIf { file.ready }
    val kind = info?.let { artifactKindForFile(it.name) }?.takeIf { withinArtifactCap(info.size) }
    var chosen by rememberSaveable(file.key) { mutableStateOf<Boolean?>(null) }
    val preview = chosen ?: previewFirst
    val items = fileMenu(file, actions, preview = preview.takeIf { kind != null }, onPreview = { chosen = !preview })
    Column {
        ChatFileRow(file, items, onOpen = { info?.let(actions.open) }, thumbnail = thumbnail)
        if (kind != null && preview) {
            val artifact by produceState<Artifact?>(null, info.absolutePath, info.size) {
                value = withContext(Dispatchers.IO) { runCatching { Artifact(kind, File(info.absolutePath).readText(), info.name) }.getOrNull() }
            }
            val context = LocalContext.current
            val feedback = Locus.feedback
            artifact?.let {
                ArtifactCard(
                    it,
                    Modifier.padding(start = Spacing.sm, end = Spacing.sm, bottom = Spacing.sm),
                    canSave = false,
                    // The page whole, with the network, is the user's call, in an app of their choosing.
                    onOpenElsewhere = { openWith(context, info, feedback) },
                )
            }
        }
    }
}

/** A lone picture, large: a tall one (a full-page screenshot) shows its top. A tap opens it. */
@Composable
private fun LargePicture(info: SentFileInfo, onOpen: () -> Unit) {
    val open by androidx.compose.runtime.rememberUpdatedState(onOpen)
    val image = rememberThumb(info, LARGE_PX) ?: return
    // Not a stop of its own for TalkBack: the row under it reads and opens the same file.
    Image(
        bitmap = image,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        alignment = Alignment.TopCenter,
        modifier = Modifier.fillMaxWidth().heightIn(max = Sizes.inlineScroll)
            .clip(MaterialTheme.shapes.large.copy(bottomStart = CornerSize(0.dp), bottomEnd = CornerSize(0.dp)))
            .pointerInput(info.absolutePath) { detectTapGestures { open() } },
    )
}

/** The right-pointing chevron turned to point up (open) or down (folded). */
internal const val FILES_CHEVRON_UP = 270f
internal const val FILES_CHEVRON_DOWN = 90f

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

/** Roughly the card's width at the densest screens. */
private const val LARGE_PX = 512
