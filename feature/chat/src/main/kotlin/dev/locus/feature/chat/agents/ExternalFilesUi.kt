package dev.locus.feature.chat.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.acp.ExternalAttachment
import dev.locus.core.data.acp.ExternalFile
import dev.locus.core.data.acp.ExternalFileView
import dev.locus.core.data.acp.LocalFileRefs
import dev.locus.core.designsystem.Spacing
import dev.locus.core.model.Part
import dev.locus.feature.chat.ChatItem
import dev.locus.feature.chat.R
import dev.locus.feature.chat.SentFileCard
import dev.locus.feature.chat.SentFileInfo

/** The key a file from the agent is looked up by ([ExternalChatViewModel.files]): one Locus saved, or a path on the agent's machine. */
internal fun fileKey(file: ExternalFile): String = if (file.stored) "stored:${file.path}" else "agent:${file.path}"

internal fun fileKey(ref: LocalFileRefs.Ref): String = "agent:${ref.path}"

/**
 * A file or picture from the agent as the normal chat shows the files its agent sends ([SentFileCard]):
 * the picture or the file's icon, its name and size, Open / Share / Save. A file that isn't there says
 * so; one on the SSH machine is named, not fetched; one still being looked up says that.
 */
@Composable
internal fun ExternalFileCard(key: String, name: String, files: Map<String, ExternalFileView>, modifier: Modifier = Modifier) {
    when (val view = files[key]) {
        is ExternalFileView.Ready -> SentFileCard(
            ChatItem.SentFile(key, view.storedPath, note = null, file = SentFileInfo(view.name, view.size, view.absolutePath, view.mimeType, view.storedPath)),
            modifier,
        )
        is ExternalFileView.Missing -> SentFileCard(ChatItem.SentFile(key, view.path.ifEmpty { name }, note = null), modifier, missingNote = stringResource(R.string.external_file_missing))
        is ExternalFileView.Remote -> SentFileCard(ChatItem.SentFile(key, view.path, note = null), modifier, missingNote = stringResource(R.string.external_file_remote, view.path))
        null -> SentFileCard(ChatItem.SentFile(key, name, note = null), modifier, missingNote = stringResource(R.string.external_file_looking))
    }
}

/** The cards under a reply: the files the agent sent, then the ones its text names. */
@Composable
internal fun ReplyFiles(sent: List<ExternalFile>, named: List<LocalFileRefs.Ref>, files: Map<String, ExternalFileView>) {
    if (sent.isEmpty() && named.isEmpty()) return
    // A file the agent both sent and named in its text shows once.
    val sentFiles = sent.mapNotNull { files[fileKey(it)] as? ExternalFileView.Ready }.map { it.name to it.size }.toSet()
    val shownNamed = named.filter { ref -> (files[fileKey(ref)] as? ExternalFileView.Ready)?.let { (it.name to it.size) !in sentFiles } ?: true }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        sent.forEach { ExternalFileCard(fileKey(it), it.name, files) }
        shownNamed.forEach { ExternalFileCard(fileKey(it), it.path.substringAfterLast('/'), files) }
    }
}

/** What the user sent with a message, as the normal chat's bubble shows it ([dev.locus.feature.chat.SentAttachments]). */
internal fun ExternalAttachment.asPart(): Part.Attachment = Part.Attachment(name, mimeType, path, workspacePath = path.removePrefix("/workspace/"), sizeBytes = size)
