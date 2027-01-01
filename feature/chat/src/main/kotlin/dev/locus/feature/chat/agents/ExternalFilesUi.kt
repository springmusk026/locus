package dev.locus.feature.chat.agents

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import dev.locus.core.data.acp.ExternalAttachment
import dev.locus.core.data.acp.ExternalFile
import dev.locus.core.data.acp.ExternalFileView
import dev.locus.core.data.acp.LocalFileRefs
import dev.locus.core.model.Part
import dev.locus.core.markdown.artifact.artifactKindForFile
import dev.locus.feature.chat.ChatFile
import dev.locus.feature.chat.ChatFilesGroup
import dev.locus.feature.chat.SentFileInfo
import dev.locus.feature.chat.distinctFiles

/** The key a file from the agent is looked up by ([ExternalChatViewModel.files]): one Locus saved, or a path on the agent's machine. */
internal fun fileKey(file: ExternalFile): String = if (file.stored) "stored:${file.path}" else "agent:${file.path}"

internal fun fileKey(ref: LocalFileRefs.Ref): String = "agent:${ref.path}"

/**
 * A file from the agent as the chat's file list shows it ([ChatFile]): found on the phone, not there, on
 * the SSH machine (named, not fetched), or still being looked up. [path] is the path as the agent named it;
 * [changed]: workspace paths the agent changed this turn.
 */
internal fun chatFileOf(key: String, name: String, path: String, view: ExternalFileView?, changed: Set<String> = emptySet()): ChatFile = when (view) {
    is ExternalFileView.Ready -> ChatFile(
        key, view.name, path.ifEmpty { view.storedPath }, ChatFile.Status.READY,
        info = SentFileInfo(view.name, view.size, view.absolutePath, view.mimeType, view.storedPath),
        changed = view.storedPath in changed,
    )
    is ExternalFileView.Missing -> ChatFile(key, name, view.path.ifEmpty { path }, ChatFile.Status.MISSING)
    is ExternalFileView.Remote -> ChatFile(key, name, view.path.ifEmpty { path }, ChatFile.Status.REMOTE)
    null -> ChatFile(key, name, path, ChatFile.Status.LOOKING)
}

/**
 * A reply's files, in order: the ones the agent sent, then the ones its text names, once each. A file it
 * both sent (saved as a copy in the chat's inbox) and named in its text, the same name and size, shows once,
 * as the one it sent. A file it only named, whose lines the turn's changes show right after ([listed]), is left to them,
 * unless it's one to look at whole ([shownWhole]).
 */
internal fun replyFiles(sent: List<ExternalFile>, named: List<LocalFileRefs.Ref>, files: Map<String, ExternalFileView>, changed: Set<String>, listed: Set<String> = emptySet()): List<ChatFile> {
    val fromSent = sent.map { chatFileOf(fileKey(it), it.name, if (it.stored) "" else it.path, files[fileKey(it)], changed) }
    val sentFiles = fromSent.mapNotNull { f -> f.info?.takeIf { f.ready }?.let { it.name to it.size } }.toSet()
    val fromNamed = named.map { chatFileOf(fileKey(it), it.path.substringAfterLast('/'), it.path, files[fileKey(it)], changed) }
        .filterNot { f -> f.info?.takeIf { f.ready }?.let { (it.name to it.size) in sentFiles } == true }
        .filterNot { f -> f.ready && f.info?.relativePath in listed && !f.shownWhole }
    return distinctFiles(fromSent + fromNamed)
}

/** A picture, a page or a document: what it looks like says more than its lines. */
private val ChatFile.shownWhole: Boolean get() = image || artifactKindForFile(name) != null || name.endsWith(".md", ignoreCase = true)

/** The list under a reply: the files the agent sent, then the ones its text names ([replyFiles]). */
@Composable
internal fun ReplyFiles(row: ExternalRow.Reply, files: Map<String, ExternalFileView>) {
    val list = remember(row, files) { replyFiles(row.item.files, row.refs, files, row.changed, row.listed) }
    ChatFilesGroup(list, "files:${row.key}")
}

/** The files a tool call made, as one list under its row. */
@Composable
internal fun ToolFiles(callId: String, made: List<ExternalFile>, files: Map<String, ExternalFileView>, modifier: Modifier = Modifier) {
    val list = remember(made, files) { distinctFiles(made.map { chatFileOf(fileKey(it), it.name, if (it.stored) "" else it.path, files[fileKey(it)]) }) }
    ChatFilesGroup(list, "tool-files:$callId", modifier, onCard = true)
}

/** What the user sent with a message, as the normal chat's bubble shows it ([dev.locus.feature.chat.SentAttachments]). */
internal fun ExternalAttachment.asPart(): Part.Attachment = Part.Attachment(name, mimeType, path, workspacePath = path.removePrefix("/workspace/"), sizeBytes = size)
