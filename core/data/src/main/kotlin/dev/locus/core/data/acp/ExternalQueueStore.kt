package dev.locus.core.data.acp

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.di.IoDispatcher
import dev.locus.core.data.repository.deleteSaved
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coding-agent chats' queued messages ([ExternalChatState.queue]), one small JSON file per chat in no-backup storage,
 * as [dev.locus.core.data.agent.MessageQueue] keeps a Locus chat's: no database change, and a restored backup never
 * brings back a stale queue. Files go as paths, never bytes: a file link or a file's text is kept as a link to the
 * file; a picture or a recording sent inline isn't kept, and its chip goes with it. [dir] null keeps nothing (tests).
 */
@Singleton
class ExternalQueueStore(private val dir: File?, private val io: CoroutineDispatcher = Dispatchers.IO) {
    @Inject constructor(@ApplicationContext context: Context, @IoDispatcher io: CoroutineDispatcher) : this(File(context.noBackupFilesDir, DIR), io)

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(Saved.serializer())

    /** [chatId]'s saved queue, oldest first; empty when there's none or it can't be read. */
    suspend fun load(chatId: String): List<ExternalQueued> = withContext(io) {
        val file = fileOf(chatId)?.takeIf { it.isFile } ?: return@withContext emptyList()
        // A message that was only an inline picture comes back with nothing to send: dropped.
        runCatching { json.decodeFromString(serializer, file.readText()) }.getOrDefault(emptyList()).map { it.queued() }
            .filter { it.text.isNotBlank() || it.blocks.isNotEmpty() }
    }

    /** Keeps [queue] as [chatId]'s; an empty one removes the file. */
    suspend fun save(chatId: String, queue: List<ExternalQueued>) = withContext(io) {
        val file = fileOf(chatId) ?: return@withContext
        runCatching {
            if (queue.isEmpty()) {
                file.delete()
            } else {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(json.encodeToString(serializer, queue.map(::saved)))
                if (!tmp.renameTo(file)) {
                    file.delete()
                    tmp.renameTo(file)
                }
            }
        }
        Unit
    }

    /** Deletes what is kept for deleted chat [chatId], a temporary file a [save] cut short left included; false when some of it is still there. */
    suspend fun forget(chatId: String): Boolean = withContext(io) { dir?.takeIf { SAFE_ID.matches(chatId) }?.deleteSaved(chatId, SUFFIX) != false }

    private fun fileOf(chatId: String): File? = dir?.takeIf { SAFE_ID.matches(chatId) }?.let { File(it, chatId + SUFFIX) }

    @Serializable
    private data class Saved(
        val id: String,
        val text: String,
        val at: Long,
        val preface: String? = null,
        val links: List<Link> = emptyList(),
        val attachments: List<ExternalAttachment> = emptyList(),
    ) {
        fun queued() = ExternalQueued(id, text, at, links.map { AcpPromptBlock.Link(it.uri, it.name, it.mimeType, it.size) }, attachments, preface)
    }

    @Serializable
    private data class Link(val uri: String, val name: String, val mimeType: String? = null, val size: Long? = null)

    private companion object {
        const val DIR = "external-queue"
        const val SUFFIX = ".json"

        /** Chat ids are UUIDs; anything else never becomes a path. */
        val SAFE_ID = Regex("[A-Za-z0-9_-]{1,80}")

        /** [q] with its files as paths: links kept, a file's text as a link to it, inline bytes dropped with their chips. */
        fun saved(q: ExternalQueued): Saved {
            val paired = q.blocks.size == q.attachments.size
            val kept = q.blocks.mapIndexedNotNull { i, b -> linkOf(b)?.let { it to q.attachments.getOrNull(i)?.takeIf { paired } } }
            val chips = if (paired) kept.mapNotNull { it.second } else q.attachments.filter { !it.image }
            return Saved(q.id, q.text, q.at, q.preface, kept.map { it.first }, chips)
        }

        private fun linkOf(block: AcpPromptBlock): Link? = when (block) {
            is AcpPromptBlock.Link -> Link(block.uri, block.name, block.mimeType, block.size)
            is AcpPromptBlock.Resource -> Link(block.uri, block.uri.substringAfterLast('/'), block.mimeType)
            else -> null
        }
    }
}
