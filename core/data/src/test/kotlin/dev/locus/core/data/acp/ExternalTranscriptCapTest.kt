package dev.locus.core.data.acp

import dev.locus.core.data.acp.ExternalTranscriptCap.BUDGET_BYTES
import dev.locus.core.data.acp.ExternalTranscriptCap.FIELD_CHARS
import dev.locus.core.data.acp.ExternalTranscriptCap.FIELD_KEEP
import dev.locus.core.data.acp.ExternalTranscriptCap.MARKER
import dev.locus.core.data.acp.ExternalTranscriptCap.OLD_CHARS
import dev.locus.core.data.acp.ExternalTranscriptCap.RECENT_ITEMS
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The stored transcript's cap (docs/design/external-agents.md, "Storage"): per text, then the whole, oldest first. */
class ExternalTranscriptCapTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Keeps what it's given, named after the item. */
    private class Recording : ExternalTranscriptCap.Keeper {
        val kept = LinkedHashMap<String, String>()

        override fun keep(key: String, text: String): String {
            kept[key] = text
            return "$key.txt"
        }
    }

    /** A text whose start, middle and end can be told apart. */
    private fun long(length: Int, tag: String = "x") = "START-$tag " + "m".repeat(length - 2 * (7 + tag.length)) + " END-$tag"

    private fun transcript(vararg items: ExternalItem) = ExternalTranscript(items = items.toList(), next = items.size)

    @Test
    fun `a long text keeps its start and end around the marker, and its full text is kept`() {
        val full = long(50_000)
        val keeper = Recording()
        val fitted = ExternalTranscriptCap.fit(transcript(ExternalItem.User("u0", "Fix it", 1), ExternalItem.Agent("a1", full)), keeper)

        val agent = fitted.transcript.items[1] as ExternalItem.Agent
        assertEquals(full.take(FIELD_KEEP) + MARKER + full.takeLast(FIELD_KEEP), agent.text)
        assertTrue(agent.text.startsWith("START-x") && agent.text.endsWith("END-x"))
        assertEquals(ExternalShortened("a1.txt"), agent.shortened)
        assertEquals(mapOf("a1" to full), keeper.kept)
        // The user's short message is as it was, and what's stored is the shortened one.
        assertEquals(ExternalItem.User("u0", "Fix it", 1), fitted.transcript.items[0])
        assertEquals(fitted.transcript, ExternalTranscript.decode(fitted.json))
    }

    @Test
    fun `a transcript within the limits is stored as it is, nothing kept`() {
        val t = transcript(ExternalItem.User("u0", "Hi", 1), ExternalItem.Agent("a1", "x".repeat(FIELD_CHARS)), ExternalItem.Thought("t2", "hmm"))
        val keeper = Recording()
        val fitted = ExternalTranscriptCap.fit(t, keeper)
        assertSame(t, fitted.transcript)
        assertEquals(t.encode(), fitted.json)
        assertTrue(keeper.kept.isEmpty())
    }

    @Test
    fun `every kind of text is cut, the user's, thoughts, notices, a tool's title, input and outputs`() {
        val call = AcpToolCall(
            "c", long(30_000, "title"), AcpToolKind.EXECUTE, AcpToolStatus.COMPLETED,
            content = listOf(AcpToolContent.Text(long(25_000, "out")), AcpToolContent.Terminal("t", output = long(21_000, "term"))),
            input = long(22_000, "in"),
        )
        val keeper = Recording()
        val items = ExternalTranscriptCap.fit(
            transcript(
                ExternalItem.User("u0", long(40_000, "user"), 1),
                ExternalItem.Thought("t1", long(40_000, "thought")),
                ExternalItem.Tool("c2", call),
                ExternalItem.Notice("n3", ExternalItem.Notice.Kind.FAILED, long(30_000, "err")),
            ),
            keeper,
        ).transcript.items

        val user = items[0] as ExternalItem.User
        assertTrue(MARKER in user.text && user.text.length < FIELD_CHARS)
        assertEquals(ExternalShortened("u0.txt"), user.shortened)
        assertEquals(ExternalShortened("t1.txt"), items[1].shortened)
        val tool = items[2] as ExternalItem.Tool
        assertTrue(tool.call.title.startsWith("START-title") && MARKER in tool.call.title)
        assertTrue(assertNotNull(tool.call.input).endsWith("END-in") && MARKER in tool.call.input!!)
        assertTrue(MARKER in (tool.call.content[0] as AcpToolContent.Text).text)
        assertTrue(MARKER in assertNotNull((tool.call.content[1] as AcpToolContent.Terminal).output))
        assertEquals(ExternalShortened("c2.txt"), tool.shortened)
        // The tool's file has everything it said, whole.
        val file = assertNotNull(keeper.kept["c2"])
        listOf(call.title, call.input!!, (call.content[0] as AcpToolContent.Text).text).forEach { assertTrue(it in file) }
        // A notice's detail is cut, with no file.
        val notice = items[3] as ExternalItem.Notice
        assertTrue(MARKER in assertNotNull(notice.detail))
        assertNull(notice.shortened)
        assertEquals(setOf("u0", "t1", "c2"), keeper.kept.keys)
    }

    @Test
    fun `many short outputs of one call are cut as one`() {
        val outputs = List(10) { AcpToolContent.Text("line $it " + "o".repeat(5_000)) }
        val call = AcpToolCall("c", "Run", content = listOf(AcpToolContent.Diff("/workspace/a.kt", null, "val a = 1")) + outputs)
        val tool = ExternalTranscriptCap.fit(transcript(ExternalItem.Tool("c0", call)), Recording()).transcript.items[0] as ExternalItem.Tool
        assertEquals(2, tool.call.content.size)
        assertTrue(tool.call.content[0] is AcpToolContent.Diff)
        val text = (tool.call.content[1] as AcpToolContent.Text).text
        assertTrue(text.startsWith("line 0") && text.endsWith("o") && MARKER in text)
    }

    @Test
    fun `a cut never splits a character made of two`() {
        val emoji = "\uD83D\uDE00"
        val full = emoji.repeat(30_000)
        val cut = ExternalTranscriptCap.cut(full, FIELD_CHARS, FIELD_KEEP + 1)
        val (head, tail) = cut.split(MARKER)
        assertTrue(head.all { it.isSurrogate() } && head.length % 2 == 0)
        assertTrue(tail.length % 2 == 0 && tail.first().isHighSurrogate())
    }

    @Test
    fun `over the budget the oldest items go short first, the newest stay whole and every user message stays`() {
        val items = buildList {
            repeat(200) { i ->
                if (i % 10 == 0) add(ExternalItem.User("u$i", "Step $i, please", i.toLong()))
                // Under the per-text limit each, about 3.6 MB together.
                else add(ExternalItem.Tool("c$i", AcpToolCall("call$i", "Read file $i", content = listOf(AcpToolContent.Text("o".repeat(19_000))))))
            }
        }
        val t = ExternalTranscript(items = items, next = items.size)
        val keeper = Recording()
        val fitted = ExternalTranscriptCap.fit(t, keeper)
        val out = fitted.transcript.items

        assertTrue(fitted.bytes <= BUDGET_BYTES, "stored ${fitted.bytes} bytes")
        assertEquals(fitted.json.toByteArray().size.toLong(), fitted.bytes)
        assertEquals(items.map { it.key }, out.map { it.key })
        assertEquals(items.filterIsInstance<ExternalItem.User>(), out.filterIsInstance<ExternalItem.User>())
        // Oldest first: the first call is short, the last older one wasn't needed, the newest are as they were.
        val first = out[1] as ExternalItem.Tool
        assertTrue((first.call.content[0] as AcpToolContent.Text).text.length <= OLD_CHARS)
        assertEquals(ExternalShortened("c1.txt"), first.shortened)
        assertEquals("o".repeat(19_000), keeper.kept["c1"]?.substringAfter("\n\n"))
        assertEquals(items[items.size - RECENT_ITEMS - 1], out[items.size - RECENT_ITEMS - 1])
        assertEquals(items.takeLast(RECENT_ITEMS), out.takeLast(RECENT_ITEMS))
    }

    @Test
    fun `an old diff becomes its path, and an item shortened before keeps its file`() {
        val diff = AcpToolCall("d", "Edit", content = listOf(AcpToolContent.Diff("/workspace/big.txt", "a".repeat(150_000), "b".repeat(150_000))))
        val before = ExternalItem.Agent("a0", "x".repeat(FIELD_CHARS - 1_000), shortened = ExternalShortened("a0.txt"))
        val filler = List(RECENT_ITEMS + 10) { i -> ExternalItem.Tool("c${i + 2}", AcpToolCall("k$i", "Read", content = listOf(AcpToolContent.Text("y".repeat(18_000))))) }
        val t = ExternalTranscript(items = listOf(before, ExternalItem.Tool("c1", diff)) + filler, next = 99)
        val keeper = Recording()
        val out = ExternalTranscriptCap.fit(t, keeper).transcript.items

        val shortAgent = out[0] as ExternalItem.Agent
        assertTrue(shortAgent.text.length <= OLD_CHARS)
        assertEquals(ExternalShortened("a0.txt"), shortAgent.shortened)
        assertTrue("a0" !in keeper.kept, "its file has the full text; the shortened one must not replace it")
        val path = (out[1] as ExternalItem.Tool).call.content.single() as AcpToolContent.Text
        assertEquals("/workspace/big.txt" + MARKER.trimEnd(), path.text)
        assertTrue(assertNotNull(keeper.kept["c1"]).endsWith("b".repeat(150_000)))
    }

    @Test
    fun `recent big edits are cut too when the older items aren't enough, user messages kept`() {
        // Only recent items, each a diff the per-text step leaves (under AcpToolContent.MAX_DIFF): about 6 MB together.
        val items = buildList {
            repeat(RECENT_ITEMS) { i ->
                if (i % 5 == 0) add(ExternalItem.User("u$i", "Edit $i", i.toLong()))
                else add(ExternalItem.Tool("c$i", AcpToolCall("e$i", "Edit big$i.txt", AcpToolKind.EDIT, content = listOf(AcpToolContent.Diff("/workspace/big$i.txt", "a".repeat(120_000), "b".repeat(120_000))))))
            }
        }
        val keeper = Recording()
        val fitted = ExternalTranscriptCap.fit(ExternalTranscript(items = items, next = items.size), keeper)

        assertTrue(fitted.bytes <= BUDGET_BYTES, "stored ${fitted.bytes} bytes")
        assertEquals(items.map { it.key }, fitted.transcript.items.map { it.key })
        assertEquals(items.filterIsInstance<ExternalItem.User>(), fitted.transcript.items.filterIsInstance<ExternalItem.User>())
        // Oldest first: the first edit is its path now, with its full text kept; the newest edit wasn't needed.
        val first = fitted.transcript.items[1] as ExternalItem.Tool
        assertEquals("/workspace/big1.txt" + MARKER.trimEnd(), (first.call.content.single() as AcpToolContent.Text).text)
        assertTrue(assertNotNull(keeper.kept["c1"]).endsWith("b".repeat(120_000)))
        assertEquals(items.last(), fitted.transcript.items.last())
    }

    @Test
    fun `UTF-8 sizes are counted as SQLite stores them`() {
        listOf("plain", "é ü ß", "中文字符", "\uD83D\uDE00 emoji", "").forEach { s ->
            assertEquals(s.toByteArray().size.toLong(), ExternalTranscriptCap.utf8Bytes(s), s)
        }
        // A lone surrogate counts as its 3-byte replacement character: never less than it may take.
        assertEquals(3, ExternalTranscriptCap.utf8Bytes("\uD800"))
    }

    @Test
    fun `full texts are files in the chat's folder, written once, deleted with the chat and swept when the chat is gone`() = runTest {
        val root = tmp.newFolder()
        val store = ExternalFullTexts(root)
        val chat = "0b6c1f7e-1d2a-4c55-9e1f-2f3a4b5c6d7e"
        val full = long(30_000)
        val batch = store.batch(chat)
        val fitted = ExternalTranscriptCap.fit(transcript(ExternalItem.Agent("a0", full)), batch)
        batch.write()

        val shortened = assertNotNull(fitted.transcript.items[0].shortened)
        val file = assertNotNull(store.file(chat, assertNotNull(shortened.file)))
        assertEquals(full, file.readText())
        // The same text again isn't written again (an open chat is saved every few seconds).
        file.setLastModified(1_000)
        store.batch(chat).also { ExternalTranscriptCap.fit(transcript(ExternalItem.Agent("a0", full)), it) }.write()
        assertEquals(1_000, file.lastModified())
        // Grown, it is.
        store.batch(chat).also { ExternalTranscriptCap.fit(transcript(ExternalItem.Agent("a0", "$full more")), it) }.write()
        assertEquals("$full more", file.readText())
        // Nothing outside the chat's folder.
        assertNull(store.file(chat, "../a0.txt"))
        assertNull(store.batch("../x").keep("a0", full))

        val other = "1c2d3e4f-0000-4c55-9e1f-2f3a4b5c6d7e"
        store.batch(other).also { it.keep("a0", "kept") }.write()
        store.sweep { it == other }
        assertNull(store.file(chat, "a0.txt"))
        assertNotNull(store.file(other, "a0.txt"))
        store.delete(other)
        assertNull(store.file(other, "a0.txt"))
    }

    @Test
    fun `a temp file a killed run left in a live chat's folder is gone after the next write, and the full texts stay`() = runTest {
        val root = tmp.newFolder()
        val chat = "0b6c1f7e-1d2a-4c55-9e1f-2f3a4b5c6d7e"
        val folder = java.io.File(root, "agent-full-texts-test/$chat").apply { mkdirs() }
        // The app killed between the temp file and its rename, in an earlier run.
        val leftover = java.io.File(folder, "a0.txt4821.tmp").apply { writeText("half"); setLastModified(1_000) }
        val kept = java.io.File(folder, "a1.txt").apply { writeText("an older full text"); setLastModified(1_000) }
        val store = ExternalFullTexts(folder.parentFile)
        // A save of this run writing at the same time: its temp file isn't a leftover.
        val inFlight = java.io.File(folder, "a2.txt9137.tmp").apply { writeText("writing") }

        store.batch(chat).also { it.keep("a0", "kept now") }.write()

        assertTrue(!leftover.exists(), "left: ${folder.list()?.toList()}")
        assertTrue(inFlight.exists())
        assertEquals("an older full text", kept.readText())
        assertEquals("kept now", assertNotNull(store.file(chat, "a0.txt")).readText())
    }
}
