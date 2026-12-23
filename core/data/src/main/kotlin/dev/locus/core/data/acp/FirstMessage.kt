package dev.locus.core.data.acp

import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.Part

/** A first message whose files the chat has yet to send, from home to a machine ([ExternalAgents.takeFirst]). */
data class FirstMessage(val text: String, val files: List<Part.Attachment>)

/** The home composer's [attachments] (Locus's copies in [workspace]) for an agent on the phone: pictures as pictures, other files as links. */
internal suspend fun ExternalAgents.homeBlocks(workspace: Workspace, attachments: List<Part.Attachment>): List<Pair<AcpPromptBlock, ExternalAttachment>> {
    val (images, rest) = attachments.partition { it.mimeType.startsWith("image/") }
    val pictures = images.mapNotNull { a ->
        pictureBlock(a.path, a.mimeType)?.let { it to ExternalAttachment(a.name, a.path, a.mimeType, image = true, size = a.sizeBytes) }
    }
    val others = rest.mapNotNull { a -> runCatching { workspace.stored(java.io.File(a.path)) }.getOrNull() }
    // Nothing to look up without files: no hop to the IO threads (a test waits on this in virtual time).
    return (if (others.isEmpty()) emptyList() else mentionBlocks(ExternalWhere.Phone(""), others, embed = false)) + pictures
}
