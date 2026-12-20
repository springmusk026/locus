package dev.locus.core.data.chatimport

import dev.locus.core.model.ChatImportSource
import dev.locus.core.model.Role
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * One conversation of a Claude export (`conversations.json`, also inside `conversations-000.zip` in the
 * per-category exports): `{uuid, name, created_at, updated_at, chat_messages: [{uuid, sender, text,
 * content: [blocks], created_at, attachments, files, parent_message_uuid}]}`. Undocumented; see
 * docs/design/import-chats.md for what this reads and the sources.
 *
 * Exports since spring 2026 link messages with `parent_message_uuid` (edits and retries are siblings);
 * older ones are a flat list, read in time order.
 */
internal object ClaudeExport {
    /** The parent Claude writes for a conversation's first message. */
    private const val ROOT = "00000000-0000-4000-8000-000000000000"

    /** Blocks that are deliberately not shown: reasoning, tool plumbing and Claude's own bookkeeping. */
    private val HIDDEN_BLOCKS = setOf("thinking", "redacted_thinking", "tool_use", "tool_result", "server_tool_use", "web_search_tool_result", "injected_prompt_block", "token_budget")

    /** Most of an attachment's extracted text that's imported; the rest is cut with a note. */
    private const val MAX_ATTACHMENT_CHARS = 200_000

    fun isConversation(obj: JsonObject) = obj.containsKey("chat_messages") || (obj.containsKey("uuid") && obj["messages"] is JsonArray)

    fun parse(obj: JsonObject, attachedLabel: (String) -> String = { "Attached: $it" }): ParsedEntry {
        val list = obj.arr("chat_messages") ?: obj.arr("messages") ?: return ParsedEntry.Unreadable("no chat_messages")
        val created = obj["created_at"].epochMillis()
        val updated = obj["updated_at"].epochMillis()
        val (raw, unknown) = readMessages(list, attachedLabel)
        val nodes = chained(raw)
        val start = created ?: nodes.mapNotNull { it.createdAt }.minOrNull() ?: 0L
        val tree = ExportTree.build(nodes, obj.text("current_leaf_message_uuid"), start)
        if (tree.messages.isEmpty()) return ParsedEntry.Empty(ChatImportSource.CLAUDE)
        val end = maxOf(updated ?: 0L, tree.messages.maxOf { it.createdAt }, start)
        val title = obj.text("name")?.trim()?.takeIf { it.isNotEmpty() }
        // The name as exported, not [title]: a chat imported before 0.5.0 keeps its id, so a re-import finds it. 0.5.0
        // hashed the trimmed name, which a re-import finds too ([ImportedChat.earlierSourceId]).
        val uuid = obj.text("uuid")
        val firstText = tree.messages.first().text.take(200)
        val sourceId = uuid ?: ExportIds.derived(obj.text("name"), created?.toString(), firstText)
        val earlier = if (uuid == null) ExportIds.derived(title, created?.toString(), firstText).takeIf { it != sourceId } else null
        return ParsedEntry.Chat(
            ImportedChat(
                source = ChatImportSource.CLAUDE,
                sourceId = sourceId,
                title = title,
                createdAt = start,
                updatedAt = end,
                messages = tree.messages,
                activeLeaf = tree.activeLeaf,
                unknownParts = unknown,
                notImported = tree.messages.flatMap { it.notImported },
                imagesNotImported = tree.messages.sumOf { it.imagesNotImported },
                filesNotImported = tree.messages.sumOf { it.filesNotImported },
                model = obj.text("model"),
                earlierSourceId = earlier,
            ),
        )
    }

    /** Every message of [list] as a node, with how many parts of them this parser couldn't read. */
    private fun readMessages(list: JsonArray, attachedLabel: (String) -> String): Pair<List<RawNode>, Int> {
        var unknown = 0
        val raw = ArrayList<RawNode>(list.size)
        list.forEachIndexed { i, element ->
            val m = element as? JsonObject
            if (m == null) {
                unknown++
            } else {
                val read = readMessage(i, m, attachedLabel)
                raw += read.node
                unknown += read.unknown
            }
        }
        return raw to unknown
    }

    private class Read(val node: RawNode, val unknown: Int)

    private fun readMessage(i: Int, m: JsonObject, attachedLabel: (String) -> String): Read {
        val id = m.text("uuid") ?: "m$i"
        val role = roleOf(m.text("sender"))
        val time = m["created_at"].epochMillis()
        val parent = m.text("parent_message_uuid")?.takeIf { it != ROOT }
        if (role == null) return Read(RawNode(id, parent, shown = false, createdAt = time), 0)
        val body = MessageBody(attachedLabel)
        body.readContent(m)
        body.addAttachments(m)
        val files = body.files(m)
        return Read(
            RawNode(
                id, parent, shown = body.text.isNotEmpty() || files.isNotEmpty() || body.images > 0 || body.unnamedFiles > 0, role = role, text = body.text.toString(), createdAt = time,
                notImported = files, imagesNotImported = body.images, filesNotImported = body.unnamedFiles,
            ),
            body.unknown,
        )
    }

    private fun roleOf(sender: String?): Role? = when (sender) {
        "human", "user" -> Role.USER
        "assistant" -> Role.ASSISTANT
        else -> null
    }

    /** [raw] as it is when messages are linked by parent; a flat list is chained in time order. */
    private fun chained(raw: List<RawNode>): List<RawNode> {
        val linked = raw.any { it.parentId != null }
        if (linked) return raw
        // A flat list: chain it in time order (the array isn't always in order).
        val sorted = raw.withIndex().sortedWith(compareBy({ it.value.createdAt ?: Long.MIN_VALUE }, { it.index })).map { it.value }
        return sorted.mapIndexed { i, n -> n.copy(parentId = sorted.getOrNull(i - 1)?.id) }
    }

    /** What one message's text, files and images are made of while it's read. */
    private class MessageBody(private val attachedLabel: (String) -> String) {
        val text = StringBuilder()

        // Image and document blocks name files whose bytes the export doesn't have; unnamed ones are only counted.
        private val blockFiles = ArrayList<String>()
        var images = 0
            private set
        var unnamedFiles = 0
            private set
        var unknown = 0
            private set

        private fun add(s: String?) {
            val t = s?.trim().orEmpty()
            if (t.isEmpty()) return
            if (text.isNotEmpty()) text.append("\n\n")
            text.append(t)
        }

        fun readContent(m: JsonObject) {
            val blocks = m.arr("content")
            if (blocks != null && blocks.isNotEmpty()) {
                for (b in blocks) {
                    val block = b as? JsonObject
                    if (block == null) unknown++ else readBlock(block)
                }
                // Some exports carry the text only in `text`.
                if (text.isEmpty()) add(m.text("text"))
            } else {
                add(m.text("text"))
            }
        }

        private fun readBlock(block: JsonObject) {
            when (val type = block.text("type")) {
                "text" -> add(block.text("text"))
                "voice_note" -> add(listOfNotNull(block.text("title"), block.text("text")).joinToString("\n"))
                in HIDDEN_BLOCKS -> Unit
                "image" -> block.fileName().let { name -> if (name != null) blockFiles += name else images++ }
                "document" -> block.fileName().let { name -> if (name != null) blockFiles += name else unnamedFiles++ }
                else -> if (type != null && block.text("text") != null) add(block.text("text")) else unknown++
            }
        }

        // Pasted text and documents come with their extracted text: that is imported, the file isn't.
        fun addAttachments(m: JsonObject) {
            m.arr("attachments").orEmpty().forEach { a ->
                val att = a as? JsonObject ?: return@forEach
                val content = att.text("extracted_content")?.takeIf { it.isNotBlank() } ?: return@forEach
                val name = att.text("file_name")?.trim().orEmpty()
                val body = if (content.length > MAX_ATTACHMENT_CHARS) content.take(MAX_ATTACHMENT_CHARS) + "\n…" else content
                add((if (name.isNotEmpty()) attachedLabel(name) + "\n\n" else "") + body)
            }
        }

        /** The files [m] names and this reading left out: its own, its attachments without text, and its blocks'. */
        fun files(m: JsonObject): List<String> =
            m.arr("files").orEmpty().mapNotNull { (it as? JsonObject)?.text("file_name")?.trim()?.takeIf(String::isNotEmpty) } +
                m.arr("attachments").orEmpty().mapNotNull { a ->
                    (a as? JsonObject)?.takeIf { it.text("extracted_content").isNullOrBlank() }?.text("file_name")?.trim()?.takeIf(String::isNotEmpty)
                } + blockFiles
    }

    /** The name an image or document block gives its file, if any (`file_name`, `name` or `title`). */
    private fun JsonObject.fileName(): String? = sequenceOf("file_name", "name", "title").firstNotNullOfOrNull { text(it)?.trim()?.takeIf(String::isNotEmpty) }
}
