package dev.locus.core.data.chatimport

import dev.locus.core.model.ChatImportSource
import dev.locus.core.model.Role
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Branch-level pins of [ExportTree.build], [ClaudeExport.parse] and [ChatGptExport.parse]'s message reader,
 * written before those functions were split into helpers (#359): each test says which rule it keeps.
 */
class ExportBranchesTest {
    private fun obj(json: String) = Json.parseToJsonElement(json) as JsonObject

    // ---- ExportTree.build ----

    private fun n(
        id: String,
        parent: String? = null,
        shown: Boolean = true,
        role: Role = Role.USER,
        text: String = "",
        time: Long? = null,
        files: List<String> = emptyList(),
        images: Int = 0,
    ) = RawNode(id, parent, shown, role, text, time, files, images)

    private fun build(vararg nodes: RawNode, leaf: String? = null, fallback: Long = 7L) = ExportTree.build(nodes.toList(), leaf, fallback)

    @Test
    fun `tree - the first of two nodes with one id wins`() {
        val r = build(n("a", text = "first"), n("a", text = "second"), n("b", "a"))
        assertEquals(listOf("a", "b"), r.messages.map { it.nodeId })
        assertEquals("first", r.messages.first().text)
    }

    @Test
    fun `tree - hidden messages are skipped and their children hang off the nearest shown one`() {
        val r = build(n("a"), n("h", "a", shown = false), n("h2", "h", shown = false), n("b", "h2"))
        assertEquals(listOf("a", "b"), r.messages.map { it.nodeId })
        assertEquals(listOf(null, "a"), r.messages.map { it.parentNodeId })
    }

    @Test
    fun `tree - a message with no shown ancestor, or a parent that isn't in the export, is a root`() {
        val r = build(n("h", null, shown = false), n("b", "h"), n("c", "missing"), n("s", "s"))
        assertEquals(listOf("b", "c", "s"), r.messages.map { it.nodeId })
        assertEquals(listOf(null, null, null), r.messages.map { it.parentNodeId })
    }

    @Test
    fun `tree - parents that loop keep both messages, the first one a root`() {
        val r = build(n("a", "b"), n("b", "a"))
        assertEquals(listOf("a", "b"), r.messages.map { it.nodeId })
        assertEquals(listOf(null, "a"), r.messages.map { it.parentNodeId })
    }

    @Test
    fun `tree - a message takes its own time, else the nearest ancestor's, else the chat's`() {
        val r = build(
            n("a", time = 50), n("h", "a", shown = false), n("b", "h"), n("c", "b"), n("d", "c", time = 90),
            n("e", "missing"), n("p", "q"), n("q", "p"),
        )
        val times = r.messages.associate { it.nodeId to it.createdAt }
        assertEquals(mapOf("a" to 50L, "b" to 50L, "c" to 50L, "d" to 90L, "e" to 7L, "p" to 7L, "q" to 7L), times)
    }

    @Test
    fun `tree - the result lists parents first and siblings oldest first, ties in export order`() {
        val r = build(
            n("r", time = 1), n("k1", "r", time = 30), n("k2", "r", time = 10), n("g", "k2", time = 11),
            n("k3", "r", time = 20), n("k4", "r", time = 20),
        )
        assertEquals(listOf("r", "k2", "g", "k3", "k4", "k1"), r.messages.map { it.nodeId })
        assertEquals("k1", r.activeLeaf, "the newest leaf")
    }

    @Test
    fun `tree - an assistant reply that is its parent's only child merges into it`() {
        val r = build(
            n("u"),
            n("a1", "u", role = Role.ASSISTANT, text = "A", files = listOf("f0"), images = 1),
            n("a2", "a1", role = Role.ASSISTANT, text = "  ", files = listOf("f1"), images = 2),
            n("a3", "a2", role = Role.ASSISTANT, text = "C"),
        )
        assertEquals(listOf("u", "a1"), r.messages.map { it.nodeId })
        val a1 = r.messages.last()
        assertEquals("A\n\nC", a1.text)
        assertEquals(listOf("f0", "f1"), a1.notImported)
        assertEquals(3, a1.imagesNotImported)
        assertEquals("a1", r.activeLeaf)
    }

    @Test
    fun `tree - a merge into an empty reply starts its text, a hidden step between still merges, a branch or another role does not`() {
        val empty = build(n("u"), n("a1", "u", role = Role.ASSISTANT), n("a2", "a1", role = Role.ASSISTANT, text = "B"))
        assertEquals("B", empty.messages.last().text)

        val hiddenBetween = build(n("u"), n("a1", "u", role = Role.ASSISTANT, text = "A"), n("h", "a1", shown = false), n("a2", "h", role = Role.ASSISTANT, text = "B"))
        assertEquals(listOf("u", "a1"), hiddenBetween.messages.map { it.nodeId })
        assertEquals("A\n\nB", hiddenBetween.messages.last().text)

        val branch = build(n("u"), n("a1", "u", role = Role.ASSISTANT), n("a2", "a1", role = Role.ASSISTANT), n("a3", "a1", role = Role.ASSISTANT))
        assertEquals(listOf("u", "a1", "a2", "a3"), branch.messages.map { it.nodeId })

        val roles = build(n("a1", role = Role.ASSISTANT), n("u", "a1"), n("u2", null), n("a2", "u2", role = Role.ASSISTANT))
        assertEquals(listOf("a1", "u", "u2", "a2"), roles.messages.map { it.nodeId })
    }

    @Test
    fun `tree - the active leaf is the preferred message, moved to the nearest shown one, else the newest leaf`() {
        val nodes = arrayOf(
            n("a", time = 1), n("b", "a", time = 2), n("h", "b", shown = false), n("c", "b", time = 3),
            n("x", "a", role = Role.ASSISTANT, time = 9), n("y", "x", role = Role.ASSISTANT, time = 9),
        )
        assertEquals("b", build(*nodes, leaf = "b").activeLeaf)
        assertEquals("b", build(*nodes, leaf = "h").activeLeaf, "a hidden message moves to the shown one above it")
        assertEquals("x", build(*nodes, leaf = "y").activeLeaf, "a merged message moves to the one it merged into")
        assertEquals("x", build(*nodes, leaf = "nowhere").activeLeaf, "unknown: the newest leaf")
        assertEquals("x", build(*nodes).activeLeaf)
        assertEquals("x", build(n("h", null, shown = false), n("x"), leaf = "h").activeLeaf, "no shown message above: the newest leaf")
    }

    @Test
    fun `tree - nothing shown is an empty result`() {
        assertEquals(ExportTree.Result(emptyList(), null), build())
        assertEquals(ExportTree.Result(emptyList(), null), build(n("h", shown = false), leaf = "h"))
    }

    // ---- ClaudeExport.parse ----

    private fun claude(json: String, label: (String) -> String = { "Attached: $it" }) = ClaudeExport.parse(obj(json), label)

    private fun claudeChat(json: String, label: (String) -> String = { "Attached: $it" }) = (claude(json, label) as ParsedEntry.Chat).chat

    @Test
    fun `claude - the list is chat_messages, else messages, and without either it is unreadable`() {
        assertEquals(ParsedEntry.Unreadable("no chat_messages"), claude("{}"))
        assertEquals(ParsedEntry.Empty(ChatImportSource.CLAUDE), claude("""{"chat_messages":[]}"""))
        val alt = claudeChat("""{"uuid":"u","messages":[{"uuid":"a","sender":"human","text":"hi"}]}""")
        assertEquals(listOf("hi"), alt.messages.map { it.text })
        val both = claudeChat("""{"chat_messages":[{"uuid":"a","sender":"human","text":"one"}],"messages":[{"uuid":"b","sender":"human","text":"two"}]}""")
        assertEquals(listOf("a"), both.messages.map { it.nodeId })
    }

    @Test
    fun `claude - senders become roles, other senders are hidden, a missing uuid is its position, a non-object is counted`() {
        val chat = claudeChat(
            """{"chat_messages":[5,{"sender":"human","text":"a"},{"uuid":"s","sender":"system","text":"sys"},""" +
                """{"uuid":"u3","sender":"user","text":"b"},{"uuid":"a4","sender":"assistant","text":"c"}]}""",
        )
        assertEquals(listOf("m1", "u3", "a4"), chat.messages.map { it.nodeId })
        assertEquals(listOf(null, "m1", "u3"), chat.messages.map { it.parentNodeId })
        assertEquals(listOf(Role.USER, Role.USER, Role.ASSISTANT), chat.messages.map { it.role })
        assertEquals(1, chat.unknownParts)
        assertEquals("a4", chat.activeLeaf)
        assertEquals(0L, chat.createdAt)
        assertEquals(0L, chat.updatedAt)
    }

    @Test
    fun `claude - parents link the messages, the root parent is none, and the chat's own fields are read`() {
        val messages = """[{"uuid":"a","sender":"human","text":"q","parent_message_uuid":"00000000-0000-4000-8000-000000000000","created_at":1700000000100},""" +
            """{"uuid":"b","sender":"assistant","text":"r1","parent_message_uuid":"a","created_at":1700000000200},""" +
            """{"uuid":"c","sender":"assistant","text":"r2","parent_message_uuid":"a","created_at":1700000000300}]"""
        val plain = claudeChat("""{"uuid":"id1","chat_messages":$messages}""")
        assertEquals(listOf("a", "b", "c"), plain.messages.map { it.nodeId })
        assertEquals(listOf(null, "a", "a"), plain.messages.map { it.parentNodeId })
        assertEquals("c", plain.activeLeaf)
        assertEquals("id1", plain.sourceId)
        assertNull(plain.title)
        assertNull(plain.model)
        assertEquals(1_700_000_000_100L, plain.createdAt)
        assertEquals(1_700_000_000_300L, plain.updatedAt)

        val full = claudeChat(
            """{"uuid":"id1","name":"  Bread  ","model":"claude-x","created_at":1700000000050,"updated_at":1700000000900,""" +
                """"current_leaf_message_uuid":"b","chat_messages":$messages}""",
        )
        assertEquals("b", full.activeLeaf)
        assertEquals("Bread", full.title)
        assertEquals("claude-x", full.model)
        assertEquals(1_700_000_000_050L, full.createdAt)
        assertEquals(1_700_000_000_900L, full.updatedAt)
        assertEquals(ChatImportSource.CLAUDE, full.source)

        val blankName = claudeChat("""{"name":"  ","chat_messages":[{"uuid":"a","sender":"human","text":"hello"}]}""")
        assertNull(blankName.title)
        assertEquals(ExportIds.derived("  ", null, "hello"), blankName.sourceId)
        val created = claudeChat("""{"name":"N","created_at":1700000000050,"chat_messages":[{"uuid":"a","sender":"human","text":"hello"}]}""")
        assertEquals(ExportIds.derived("N", "1700000000050", "hello"), created.sourceId)
    }

    @Test
    fun `claude - a flat list is chained by time, a message without one first, ties in file order`() {
        val chat = claudeChat(
            """{"chat_messages":[{"uuid":"x","sender":"human","text":"x","created_at":1700000000300},""" +
                """{"uuid":"y","sender":"human","text":"y","created_at":1700000000100},{"uuid":"z","sender":"human","text":"z"}]}""",
        )
        assertEquals(listOf("z", "y", "x"), chat.messages.map { it.nodeId })
        assertEquals(listOf(null, "z", "y"), chat.messages.map { it.parentNodeId })
        assertEquals(1_700_000_000_100L, chat.messages.first().createdAt)
        assertEquals(1_700_000_000_100L, chat.createdAt)
    }

    @Test
    fun `claude - blocks give text, voice notes, files and images, and count what they can't read`() {
        val chat = claudeChat(
            """{"chat_messages":[{"uuid":"a","sender":"assistant","text":"ignored","content":[""" +
                """{"type":"text","text":"Hello"},{"type":"voice_note","title":"Note","text":"spoken"},{"type":"voice_note","title":"T2"},""" +
                """{"type":"thinking","thinking":"x","text":"hidden"},{"type":"tool_use"},{"type":"token_budget"},""" +
                """{"type":"image","file_name":"  pic.png "},{"type":"image"},{"type":"image","file_name":" ","title":"Tt"},""" +
                """{"type":"document","name":"doc.pdf"},{"type":"document"},{"type":"custom","text":"extra"},{"type":"custom"},{"text":"notype"},7]}]}""",
        )
        val m = chat.messages.single()
        assertEquals("Hello\n\nNote\nspoken\n\nT2\n\nextra", m.text)
        assertEquals(listOf("pic.png", "Tt", "doc.pdf"), m.notImported)
        assertEquals(1, m.imagesNotImported)
        assertEquals(1, m.filesNotImported)
        assertEquals(3, chat.unknownParts)
        assertEquals(listOf("pic.png", "Tt", "doc.pdf"), chat.notImported)
        assertEquals(1, chat.imagesNotImported)
        assertEquals(1, chat.filesNotImported)
    }

    @Test
    fun `claude - an unnamed document is a file that wasn't imported, not an image or an unknown part`() {
        val chat = claudeChat("""{"chat_messages":[{"uuid":"a","sender":"human","content":[{"type":"document"},{"type":"image"}]}]}""")
        val m = chat.messages.single()
        assertEquals(1, m.filesNotImported)
        assertEquals(1, chat.filesNotImported)
        assertEquals(1, m.imagesNotImported)
        assertEquals(1, chat.imagesNotImported)
        assertEquals(0, chat.unknownParts)
        // A message with only an unnamed document still shows.
        assertEquals(1, claudeChat("""{"chat_messages":[{"uuid":"a","sender":"human","content":[{"type":"document"}]}]}""").messages.size)
    }

    @Test
    fun `claude - an unnamed file of a merged assistant reply is carried to the message it merges into`() {
        val chat = claudeChat(
            """{"chat_messages":[{"uuid":"q","sender":"human","text":"hi"},""" +
                """{"uuid":"a","sender":"assistant","parent_message_uuid":"q","text":"one"},""" +
                """{"uuid":"b","sender":"assistant","parent_message_uuid":"a","content":[{"type":"document"}]}]}""",
        )
        assertEquals(listOf("q", "a"), chat.messages.map { it.nodeId })
        assertEquals(1, chat.messages.last().filesNotImported)
        assertEquals(1, chat.filesNotImported)
    }

    @Test
    fun `claude - the note of a message with an unnamed file includes the file count`() {
        val chat = claudeChat("""{"chat_messages":[{"uuid":"a","sender":"human","text":"hi","content":[{"type":"document"}]}]}""")
        val texts = ImportTexts(notImported = { names, images, files -> "NOT: ${names.size} $images $files" })
        val (_, rows) = ChatImporter.entities(chat, "c1", texts)
        assertTrue("hi\\n\\nNOT: 0 0 1" in rows.single().partsJson, rows.single().partsJson)
    }

    @Test
    fun `claude - the fallback sourceId hashes the name as exported, so a chat imported before keeps its id`() {
        val chat = claudeChat("""{"name":"  Bread  ","chat_messages":[{"uuid":"a","sender":"human","text":"hello"}]}""")
        assertEquals("Bread", chat.title)
        assertEquals(ExportIds.derived("  Bread  ", null, "hello"), chat.sourceId)
        // The id earlier versions gave this chat: a re-import finds it instead of adding a copy.
        assertEquals("h6cb57be233aeff17f0f1faa6", chat.sourceId)
    }

    @Test
    fun `claude - the message text is the fallback only when the blocks gave none`() {
        val chat = claudeChat(
            """{"chat_messages":[""" +
                """{"uuid":"a","sender":"human","text":"fallback","content":[{"type":"thinking","thinking":"x"}]},""" +
                """{"uuid":"b","sender":"human","text":"empty list","content":[]},""" +
                """{"uuid":"c","sender":"human","text":"no blocks"},""" +
                """{"uuid":"d","sender":"human","text":"not a list","content":"nope"},""" +
                """{"uuid":"e","sender":"human","text":"unused","content":[{"type":"text","text":"from blocks"}]}]}""",
        )
        assertEquals(listOf("fallback", "empty list", "no blocks", "not a list", "from blocks"), chat.messages.map { it.text })
        assertEquals(0, chat.unknownParts)
    }

    @Test
    fun `claude - attachments with extracted text are imported, the others are listed as files`() {
        val json = """{"chat_messages":[{"uuid":"a","sender":"human","text":"base","attachments":[""" +
            """{"file_name":" notes.txt ","extracted_content":"body"},{"extracted_content":"anon body"},""" +
            """{"file_name":"blank.txt","extracted_content":"   "},{"file_name":"bin.dat"},"junk",{"extracted_content":""}],""" +
            """"files":[{"file_name":" f1.png "},{"file_name":" "},3,{"x":1}]}]}"""
        val m = claudeChat(json).messages.single()
        assertEquals("base\n\nAttached: notes.txt\n\nbody\n\nanon body", m.text)
        assertEquals(listOf("f1.png", "blank.txt", "bin.dat"), m.notImported)
        assertEquals("base\n\nDatei: notes.txt\n\nbody\n\nanon body", claudeChat(json) { "Datei: $it" }.messages.single().text)

        val long = claudeChat("""{"chat_messages":[{"uuid":"a","sender":"human","attachments":[{"extracted_content":"${"x".repeat(200_005)}"}]}]}""").messages.single().text
        assertEquals("x".repeat(200_000) + "\n…", long)
    }

    @Test
    fun `claude - a message shows when it has text, a file or an image, and a message with none is left out`() {
        val chat = claudeChat(
            """{"chat_messages":[{"uuid":"h","sender":"human","text":"hi"},""" +
                """{"uuid":"i","sender":"assistant","content":[{"type":"image"}]},""" +
                """{"uuid":"e","sender":"assistant","content":[]},""" +
                """{"uuid":"f","sender":"human","files":[{"file_name":"f.bin"}]}]}""",
        )
        assertEquals(listOf("h", "i", "f"), chat.messages.map { it.nodeId })
        assertEquals(listOf(null, "h", "i"), chat.messages.map { it.parentNodeId })
        assertEquals(listOf("", ""), chat.messages.drop(1).map { it.text })
        assertEquals(1, chat.imagesNotImported)
        assertEquals(listOf("f.bin"), chat.notImported)
        assertEquals(ParsedEntry.Empty(ChatImportSource.CLAUDE), claude("""{"chat_messages":[{"uuid":"e","sender":"human","content":[]},{"uuid":"s","sender":"system","text":"x"}]}"""))
    }

    // ---- ChatGptExport.readMessage, through parse ----

    private fun text(s: String) = """{"content_type":"text","parts":["$s"]}"""

    private fun gptNode(id: String, parent: String?, role: String, content: String, extra: String = "") =
        """"$id":{"id":"$id","parent":${parent?.let { "\"$it\"" } ?: "null"},"message":{"author":{"role":"$role"},"create_time":1700000000,"content":$content$extra}}"""

    private fun gptRaw(id: String, parent: String, message: String) = """"$id":{"id":"$id","parent":"$parent","message":$message}"""

    private val first = gptNode("u0", null, "user", text("hello"))

    private fun gptChat(vararg nodes: String) =
        (ChatGptExport.parse(obj("""{"id":"c","mapping":{${(listOf(first) + nodes).joinToString(",")}}}""")) as ParsedEntry.Chat).chat

    /** The one assistant message [content] (with [extra] message fields) makes after the first user message, if it shows. */
    private fun gptReply(content: String, extra: String = "") = gptChat(gptNode("x", "u0", "assistant", content, extra)).messages.singleOrNull { it.nodeId == "x" }

    @Test
    fun `chatgpt - system, tool and role-less messages, calls to tools, hidden flags, missing and hidden content are plumbing`() {
        val chat = gptChat(
            gptNode("sys", "u0", "system", text("s")),
            gptNode("tool", "u0", "tool", text("t")),
            gptRaw("norole", "u0", """{"author":{},"content":${text("n")}}"""),
            gptNode("call", "u0", "assistant", text("c"), ""","recipient":"browser""""),
            gptNode("flag1", "u0", "assistant", text("c"), ""","metadata":{"is_visually_hidden_from_conversation":true}"""),
            gptNode("flag2", "u0", "assistant", text("c"), ""","metadata":{"is_thinking_preamble_message":true}"""),
            gptNode("nocontent", "u0", "assistant", "null"),
            gptNode("ctx", "u0", "assistant", """{"content_type":"user_editable_context","parts":["c"]}"""),
            gptNode("all", "u0", "assistant", text("ok1"), ""","recipient":"all""""),
            gptNode("flags", "u0", "assistant", text("ok2"), ""","metadata":{"is_visually_hidden_from_conversation":false,"is_thinking_preamble_message":false}"""),
        )
        assertEquals(listOf("u0", "all", "flags"), chat.messages.map { it.nodeId })
        assertEquals(listOf("hello", "ok1", "ok2"), chat.messages.map { it.text })
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.ASSISTANT), chat.messages.map { it.role })
        assertEquals(0, chat.unknownParts)
    }

    @Test
    fun `chatgpt - an interactive reply reads as its Markdown fallback, a blank one is ignored`() {
        val fallback = ""","metadata":{"model_dil_v2":{"fallbackMarkdown":"Use <escape>*</escape> and <escape>a</escape> and <escape>ab</escape>"}}"""
        assertEquals("Use \\* and a and ab", gptReply(text("ignored"), fallback)?.text)
        assertEquals("used parts", gptReply(text("used parts"), ""","metadata":{"model_dil_v2":{"fallbackMarkdown":"   "}}""")?.text)
    }

    @Test
    fun `chatgpt - code, quotes and execution output are fenced or quoted`() {
        fun code(extra: String) = gptReply("""{"content_type":"code","text":"print(1)\n\n"$extra}""")?.text
        assertEquals("```python\nprint(1)\n```", code(""","language":"python""""))
        assertEquals("```\nprint(1)\n```", code(""","language":"unknown""""))
        assertEquals("```\nprint(1)\n```", code(""))
        assertEquals("```\nprint(1)\n```", code(""","language":" """"))
        assertNull(gptReply("""{"content_type":"code","text":"  "}"""))

        fun quote(fields: String) = gptReply("""{"content_type":"tether_quote"$fields}""")?.text
        assertEquals("> a\n> b\n\n— T http://x", quote(""","text":"a\nb","title":"T","url":"http://x""""))
        assertEquals("> a\n\n— u", quote(""","text":" a ","title":" ","url":"u""""))
        assertEquals("> a", quote(""","text":"a""""))
        assertNull(quote(""","text":" ","title":"T""""))

        assertEquals("```\nout\n```", gptReply("""{"content_type":"execution_output","text":"out\n"}""")?.text)
        assertNull(gptReply("""{"content_type":"execution_output"}"""))
        assertEquals(0, gptChat(gptNode("x", "u0", "assistant", """{"content_type":"code","text":" "}""")).unknownParts)
    }

    @Test
    fun `chatgpt - parts give text, images and unknown parts`() {
        val content = """{"content_type":"multimodal_text","parts":["a",5,null,true,{"content_type":"image_asset_pointer"},""" +
            """{"content_type":"audio_transcription","text":"t1"},{"content_type":"text","text":"t2"},{"content_type":"audio_asset_pointer"},""" +
            """{"content_type":"real_time_user_audio_video_asset_pointer"},{"content_type":"video_container_asset_pointer"},""" +
            """{"content_type":"mystery","text":"t3"},{"content_type":"mystery2"},["arr"]]}"""
        val chat = gptChat(gptNode("x", "u0", "assistant", content))
        val m = chat.messages.last()
        assertEquals("a\n\nt1\n\nt2\n\nt3", m.text)
        assertEquals(1, m.imagesNotImported)
        assertEquals(4, chat.unknownParts)
    }

    @Test
    fun `chatgpt - no parts reads text, and a type that gave nothing counts once`() {
        fun unknown(content: String) = gptChat(gptNode("x", "u0", "assistant", content)).unknownParts
        assertEquals("direct", gptReply("""{"content_type":"text","text":"direct"}""")?.text)
        assertEquals(1, unknown("""{"content_type":"text"}"""))
        assertEquals(1, unknown("""{"content_type":"weird"}"""))
        assertEquals(1, unknown("""{"content_type":"weird","parts":[]}"""))
        assertEquals(0, unknown("""{"content_type":"text","parts":[]}"""))
        assertEquals(0, unknown("""{"content_type":"multimodal_text","parts":[]}"""))
        assertEquals(0, unknown("""{"content_type":"weird","parts":["x"]}"""))
        assertEquals(0, unknown("""{"content_type":"weird","parts":[{"content_type":"image_asset_pointer"}]}"""))
        assertEquals("x", gptReply("""{"parts":["x"]}""")?.text)
        assertEquals(1, unknown("""{"parts":[]}"""))
    }

    @Test
    fun `chatgpt - named attachments are files, and only the images beyond the named ones are counted`() {
        val attachments = ""","metadata":{"attachments":[{"name":" a.pdf ","mime_type":"application/pdf"},{"name":"p.png","mime_type":"image/png"},""" +
            """{"mime_type":"image/jpeg"},"junk",{"name":" "}]}"""
        val three = """{"content_type":"multimodal_text","parts":["see",{"content_type":"image_asset_pointer"},{"content_type":"image_asset_pointer"},{"content_type":"image_asset_pointer"}]}"""
        val m = gptReply(three, attachments)!!
        assertEquals("see", m.text)
        assertEquals(listOf("a.pdf", "p.png"), m.notImported)
        // Three images, one of them named: the unnamed jpeg attachment is not a named match.
        assertEquals(2, m.imagesNotImported)

        val one = gptReply("""{"content_type":"multimodal_text","parts":[{"content_type":"image_asset_pointer"}]}""", attachments)!!
        assertEquals("", one.text)
        assertEquals(listOf("a.pdf", "p.png"), one.notImported)
        assertEquals(0, one.imagesNotImported)
    }

    @Test
    fun `chatgpt - an unnamed image attachment doesn't hide a real image from the count`() {
        val attachments = ""","metadata":{"attachments":[{"mime_type":"image/jpeg"},{"name":"p.png","mime_type":"image/png"}]}"""
        val image = """{"content_type":"image_asset_pointer"}"""
        val m = gptReply("""{"content_type":"multimodal_text","parts":["see",$image,$image]}""", attachments)!!
        assertEquals(listOf("p.png"), m.notImported)
        assertEquals(1, m.imagesNotImported)
        // Every image is counted once: by name or as unnamed.
        assertEquals(2, m.notImported.size + m.imagesNotImported)
    }

    @Test
    fun `chatgpt - blank execution output adds nothing`() {
        assertNull(gptReply("""{"content_type":"execution_output","text":""}"""))
        assertNull(gptReply("""{"content_type":"execution_output","text":" \n "}"""))
        assertEquals(0, gptChat(gptNode("x", "u0", "assistant", """{"content_type":"execution_output","text":""}""")).unknownParts)
    }

    @Test
    fun `chatgpt - numbers, booleans and arrays in parts count as unknown, null is ignored`() {
        fun unknown(part: String) = gptChat(gptNode("x", "u0", "assistant", """{"content_type":"text","parts":["a",$part]}""")).unknownParts
        assertEquals(0, unknown("null"))
        assertEquals(1, unknown("5"))
        assertEquals(1, unknown("1.5"))
        assertEquals(1, unknown("true"))
        assertEquals(1, unknown("false"))
        assertEquals(1, unknown("[\"arr\"]"))
    }

    @Test
    fun `chatgpt - citations and highlight marks are stripped, parts that end up blank are dropped`() {
        val parts = """["See 【12†source】 here","\ue203bold\ue204","【1†a】","Fine citeturn0search1.","the cite"]"""
        assertEquals("See here\n\nbold\n\nFine.\n\nthe cite", gptReply("""{"content_type":"text","parts":$parts}""")?.text)
        assertTrue(gptChat(gptNode("x", "u0", "assistant", """{"content_type":"text","parts":["【1†a】"]}""")).messages.none { it.nodeId == "x" })
    }
}
