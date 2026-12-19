package dev.locus.core.data.chatimport

import dev.locus.core.model.ChatImportSource
import dev.locus.core.model.Role
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One conversation of a ChatGPT export (`conversations.json`, or its shards `conversations-000.json` …):
 * `{id, title, create_time, update_time, current_node, mapping: {node id: {id, parent, children, message}}}`.
 * The format is undocumented; what this reads, and why, is in docs/design/import-chats.md.
 *
 * It keeps every branch of the tree and marks `current_node` as the one shown. `children` is ignored
 * (2026 exports dropped it): the tree is rebuilt from `parent`.
 */
internal object ChatGptExport {
    /** Content types that are never shown: the model's context, reasoning and its summaries. */
    private val HIDDEN_TYPES = setOf(
        "user_editable_context", "model_editable_context", "thoughts", "reasoning_recap",
        "system_error", "tether_browsing_display", "tether_browsing_code", "sonic_webpage",
    )

    /** Reasoning steps: an assistant text right before one is a progress note ("preamble"), not the answer. */
    private val REASONING_TYPES = setOf("thoughts", "reasoning_recap")

    /**
     * ChatGPT's citation markers, with the space before them: "【12†source】", the private-use ones
     * (U+E200 cite U+E202 turn0search0 U+E201), and what's left of those when the private-use characters
     * were lost ("citeturn0search1"). The word "cite" alone is never touched.
     */
    private val CITATIONS = Regex("[ \\t]*(?:【[^】]{0,80}†[^】]{0,80}】|\uE200[^\uE201]{0,200}\uE201|(?:cite|filecite)(?:turn\\d+[a-z_]+\\d+(?:L\\d+-L\\d+)?)+)")

    /** U+E203 and U+E204 wrap a span the reply highlights: only the characters go. */
    private val HIGHLIGHTS = Regex("[\uE203\uE204]")

    /** `<escape>*</escape>` in an interactive reply's Markdown fallback: a character meant literally. */
    private val ESCAPED = Regex("<escape>(.{1,8}?)</escape>", RegexOption.DOT_MATCHES_ALL)

    fun isConversation(obj: JsonObject) = obj.containsKey("mapping")

    fun parse(obj: JsonObject): ParsedEntry {
        val mapping = obj.obj("mapping") ?: return ParsedEntry.Unreadable("no mapping")
        val created = obj["create_time"].epochMillis()
        val updated = obj["update_time"].epochMillis()
        val (nodes, unknown) = readNodes(mapping)
        val times = nodes.mapNotNull { it.createdAt }
        val start = created ?: times.minOrNull() ?: 0L
        val tree = ExportTree.build(nodes, obj.text("current_node"), start)
        if (tree.messages.isEmpty()) return ParsedEntry.Empty(ChatImportSource.CHATGPT)
        val end = maxOf(updated ?: 0L, tree.messages.maxOf { it.createdAt }, start)
        val sourceId = obj.text("conversation_id") ?: obj.text("id") ?: ExportIds.derived(obj.text("title"), created?.toString(), tree.messages.first().text.take(200))
        return ParsedEntry.Chat(
            ImportedChat(
                source = ChatImportSource.CHATGPT,
                sourceId = sourceId,
                title = obj.text("title")?.trim()?.takeIf { it.isNotEmpty() },
                createdAt = start,
                updatedAt = end,
                messages = tree.messages,
                activeLeaf = tree.activeLeaf,
                unknownParts = unknown,
                notImported = tree.messages.flatMap { it.notImported },
                imagesNotImported = tree.messages.sumOf { it.imagesNotImported },
                model = obj.text("default_model_slug"),
            ),
        )
    }

    /** Every node of [mapping], with how many parts of them this parser couldn't read. */
    private fun readNodes(mapping: JsonObject): Pair<List<RawNode>, Int> {
        var unknown = 0
        val read = ArrayList<RawNode>(mapping.size)
        // The messages a reasoning step follows.
        val beforeReasoning = HashSet<String>()
        for ((key, value) in mapping) {
            val node = value as? JsonObject ?: continue
            val id = node.text("id") ?: key
            val parent = node.text("parent")
            val message = node.obj("message")
            if (parent != null && message?.obj("content")?.text("content_type") in REASONING_TYPES) beforeReasoning += parent
            val m = message?.let(::readMessage)
            if (m != null) unknown += m.unknown
            read += m?.node?.copy(id = id, parentId = parent) ?: RawNode(id, parent, shown = false, createdAt = message?.get("create_time").epochMillis())
        }
        // 2026 exports dropped `is_thinking_preamble_message` but kept the notes: an assistant text that a
        // reasoning step follows is one ("Thinking about how much light…"), hidden like the flagged ones.
        return read.map { n -> if (n.id in beforeReasoning && isPlainReply(n)) n.copy(shown = false) else n } to unknown
    }

    /** A shown assistant reply that is only text: nothing left out of the import. */
    private fun isPlainReply(n: RawNode) =
        n.shown && n.role == Role.ASSISTANT && n.notImported.isEmpty() && n.imagesNotImported == 0

    private class Read(val node: RawNode, val unknown: Int)

    private fun readMessage(message: JsonObject): Read {
        val time = message["create_time"].epochMillis()
        val hidden = RawNode("", null, shown = false, createdAt = time)
        val role = visibleRole(message) ?: return Read(hidden, 0)
        val content = message.obj("content") ?: return Read(hidden, 0)
        val metadata = message.obj("metadata")
        val body = Body()
        // An interactive reply keeps its widget markup in `parts` and what it reads as in Markdown here.
        val fallback = metadata?.obj("model_dil_v2")?.text("fallbackMarkdown")?.takeIf { it.isNotBlank() }
        if (fallback != null) body.add(unescape(fallback)) else body.readContent(content, content.text("content_type"))
        val files = metadata?.arr("attachments").orEmpty().mapNotNull { (it as? JsonObject)?.text("name")?.trim()?.takeIf(String::isNotEmpty) }
        // Named image attachments are listed by name (in `files`); only the other images are counted.
        val namedImages = metadata?.arr("attachments").orEmpty().count {
            val a = it as? JsonObject
            a?.text("mime_type")?.startsWith("image/") == true && !a.text("name")?.trim().isNullOrEmpty()
        }
        val unnamed = (body.images - namedImages).coerceAtLeast(0)
        val shown = body.text.isNotEmpty() || files.isNotEmpty() || unnamed > 0
        return Read(
            RawNode("", null, shown = shown, role = role, text = body.text.toString(), createdAt = time, notImported = files, imagesNotImported = unnamed),
            body.unknown,
        )
    }

    /** The role of a message the user saw, or null for plumbing: system and tool messages, calls to a tool, hidden flags and types. */
    private fun visibleRole(message: JsonObject): Role? {
        val role = when (message.obj("author")?.text("role")) {
            "user" -> Role.USER
            "assistant" -> Role.ASSISTANT
            else -> null // system and tool messages: plumbing
        }
        val recipient = message.text("recipient")
        val callsTool = recipient != null && recipient != "all"
        val metadata = message.obj("metadata")
        val flaggedHidden = metadata != null && (metadata.flag("is_visually_hidden_from_conversation") || metadata.flag("is_thinking_preamble_message"))
        val hiddenType = message.obj("content")?.text("content_type") in HIDDEN_TYPES
        return role?.takeUnless { callsTool || flaggedHidden || hiddenType }
    }

    /** What one message's text and images are made of while it's read, and the parts of it that couldn't be. */
    private class Body {
        val text = StringBuilder()
        var images = 0
            private set
        var unknown = 0
            private set

        fun add(s: String?) {
            val t = s?.let { HIGHLIGHTS.replace(CITATIONS.replace(it, ""), "") }?.trim().orEmpty()
            if (t.isEmpty()) return
            if (text.isNotEmpty()) text.append("\n\n")
            text.append(t)
        }

        fun readContent(content: JsonObject, type: String?) {
            when (type) {
                "code" -> addCode(content)
                "tether_quote" -> addQuote(content)
                "execution_output" -> add(content.text("text")?.takeIf { it.isNotBlank() }?.let { "```\n${it.trimEnd()}\n```" })
                else -> readParts(content, type)
            }
        }

        private fun addCode(content: JsonObject) {
            content.text("text")?.takeIf { it.isNotBlank() }?.let { code ->
                val language = content.text("language")?.takeIf { it.isNotBlank() && it != "unknown" }.orEmpty()
                add("```$language\n${code.trimEnd()}\n```")
            }
        }

        private fun addQuote(content: JsonObject) {
            val quote = content.text("text")?.trim().orEmpty()
            val from = listOfNotNull(content.text("title")?.takeIf { it.isNotBlank() }, content.text("url")?.takeIf { it.isNotBlank() }).joinToString(" ")
            if (quote.isNotEmpty()) add(quote.lines().joinToString("\n") { "> $it" } + if (from.isNotEmpty()) "\n\n— $from" else "")
        }

        // text, multimodal_text, and types this parser doesn't know that still carry parts or text.
        private fun readParts(content: JsonObject, type: String?) {
            val parts = content.arr("parts")
            val before = unknown
            if (parts != null) {
                for (part in parts) readPart(part)
            } else if (content.text("text") != null) {
                add(content.text("text"))
            } else {
                unknown++
            }
            // An unknown type that yielded nothing readable counts once.
            val nothingRead = text.isEmpty() && images == 0 && unknown == before
            if (type != "text" && type != "multimodal_text" && nothingRead) unknown++
        }

        private fun readPart(part: JsonElement) {
            when (part) {
                is JsonNull -> Unit
                is JsonPrimitive -> if (part.isString) add(part.content) else unknown++
                is JsonObject -> when (part.text("content_type")) {
                    "image_asset_pointer" -> images++
                    "audio_transcription", "text" -> add(part.text("text"))
                    "audio_asset_pointer", "real_time_user_audio_video_asset_pointer", "video_container_asset_pointer" -> Unit
                    else -> if (part.text("text") != null) add(part.text("text")) else unknown++
                }
                else -> unknown++
            }
        }
    }

    /** `<escape>*</escape>` as Markdown writes a literal character: `\*` for punctuation, the character itself otherwise. */
    private fun unescape(markdown: String): String = ESCAPED.replace(markdown) { m ->
        val c = m.groupValues[1]
        if (c.length == 1 && c[0] in "\\`*_{}[]()#+-.!|<>~") "\\$c" else c
    }
}
