package dev.locus.feature.chat

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import dagger.hilt.android.EntryPointAccessors
import dev.locus.core.data.repository.AttachmentFiles
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.ImageGridSize
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusFeedback
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.Part
import dev.locus.core.model.ReplyPictures
import dev.locus.core.model.ToolExtra
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The pictures of a model's own reply, under its text (docs/design/reply-pictures.md): the same grid and full-screen
 * view as a tool's ([ToolImages]), Save and Share, and a line per reason for pictures Locus didn't show. Says that the
 * model won't see them again, since "make it blue" would otherwise fail with no reason given. [chatId] is the reply's
 * chat, when known, for the shared copies' folder.
 */
@Composable
internal fun ReplyPicturesView(pictures: List<ToolExtra>, modifier: Modifier = Modifier, chatId: String? = null) {
    if (pictures.isEmpty()) return
    val shown = pictures.shownPictures()
    Column(modifier.padding(top = Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        if (shown.isNotEmpty()) {
            ToolImages(shown, size = ImageGridSize)
            SupportingText(stringResource(if (shown.size == 1) R.string.chat_reply_picture_not_sent_back else R.string.chat_reply_pictures_not_sent_back))
            PictureActions(shown, chatId)
        }
        PicturesNotShown(pictures, tooMany = ReplyPictures.MAX)
    }
}

/** The pictures among these that Locus kept. */
internal fun List<ToolExtra>.shownPictures(): List<Part.Attachment> = filterIsInstance<ToolExtra.Picture>().map { it.image }

/** Save to device (a menu of which, for several) and Share (all of them). */
@Composable
private fun PictureActions(shown: List<Part.Attachment>, chatId: String?) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val feedback = Locus.feedback
    val files = rememberFileActions()
    var choosing by remember { mutableStateOf(false) }
    // Pulled back so the first icon starts on the text's edge. At a large font Share goes under Save.
    FlowRow(Modifier.offset(x = -Spacing.md)) {
        Box {
            PictureButton(LocusIcons.Import, stringResource(R.string.chat_files_save)) {
                if (shown.size == 1) files.save(shown.single().asFile()) else choosing = true
            }
            DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
                shown.forEach { a -> DropdownMenuItem(text = { Text(a.name) }, onClick = { choosing = false; files.save(a.asFile()) }) }
            }
        }
        PictureButton(LocusIcons.Share, stringResource(R.string.chat_sentfile_share)) {
            scope.launch {
                val copies = withContext(Dispatchers.IO) { runCatching { copyPictures(attachmentFiles(context), shown, exportsDir(context, chatId)) }.getOrNull() }
                if (copies == null) feedback.show(resources.getString(R.string.chat_share_reply_failed), Tone.Critical) else sharePictures(context, copies, shown.map { it.mimeType }, feedback)
            }
        }
    }
}

@Composable
private fun PictureButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    TextButton(onClick = onClick) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(IconSize.small))
        Text(label, Modifier.padding(start = Spacing.xs))
    }
}

private fun Part.Attachment.asFile() = SentFileInfo(name, sizeBytes, path, mimeType, name)

private fun attachmentFiles(context: Context): AttachmentFiles =
    EntryPointAccessors.fromApplication(context.applicationContext, FileActionsEntryPoint::class.java).attachmentFiles()

/**
 * Copies of [pictures] in [folder] under Locus's names for them, for another app to read; the kept files are never handed
 * out. Each is in a folder named by its content, as the kept file is: every reply has an "image-1", and an app may read
 * an earlier share's only later. A copy that is there already isn't written again, only marked as new.
 */
internal fun copyPictures(files: AttachmentFiles, pictures: List<Part.Attachment>, folder: File): List<File> = pictures.map { a ->
    val kept = File(a.path)
    File(File(folder, kept.nameWithoutExtension).apply { mkdirs() }, a.name).also { copy ->
        if (copy.length() == a.sizeBytes) copy.setLastModified(System.currentTimeMillis()) else files.copyOut(kept) { copy.outputStream() }
    }
}

private fun sharePictures(context: Context, copies: List<File>, types: List<String>, feedback: LocusFeedback) {
    val uris = ArrayList(copies.map { FileProvider.getUriForFile(context, "${context.packageName}.exports", it) })
    val send = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE)
        .setType(types.distinct().singleOrNull() ?: "image/*")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    if (uris.size == 1) send.putExtra(Intent.EXTRA_STREAM, uris.single()) else send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
    send.clipData = ClipData.newRawUri(copies.first().name, uris.first()).also { clip -> uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) } }
    try {
        context.startActivity(Intent.createChooser(send, null))
    } catch (_: ActivityNotFoundException) {
        feedback.show(context.getString(R.string.chat_share_no_app_picture), Tone.Critical)
    }
}
