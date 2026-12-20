package dev.locus.core.data.acp

import dev.locus.core.model.AppSettings
import dev.locus.core.model.CustomAgent
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A transcript stored before the cap, larger than Android's CursorWindow takes in one row (docs/design/external-agents.md,
 * "Storage"). The test database's whole-row read fails past 2 MB as the framework's SQLite does, so these pass only
 * when nothing reads such a row whole: the chat opens, and is stored small from then on.
 */
class OversizedTranscriptTest {
    private val agent = CustomAgent("fake-agent", "Fake", "fake-acp")

    private fun TestScope.graph(): TestGraph = TestGraph(backgroundScope, AppSettings(customAgents = listOf(agent))).also { g ->
        g.externalAgents.launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope) }
    }

    /** About 2.8 MB as stored, in two- and three-byte characters too, from a long session: as no save writes any more. */
    private fun huge(): ExternalTranscript {
        var t = ExternalTranscript()
        repeat(100) { i ->
            t = t.user("Step $i: tidy the café's 菜单", i.toLong())
            t = t.add({ ExternalItem.Tool(it, AcpToolCall("call$i", "Read menu $i", AcpToolKind.READ, AcpToolStatus.COMPLETED, listOf(AcpToolContent.Text("é菜".repeat(5_000) + " end $i")))) }, "c")
            t = t.add({ ExternalItem.Agent(it, "Done with step $i. " + "ok ".repeat(1_000)) }, "a")
        }
        return t.add({ ExternalItem.Agent(it, "START " + "long reply ".repeat(5_000) + " END") }, "a")
    }

    @Test
    fun `a chat stored over the CursorWindow opens, shows its whole history, and is stored under the cap after`() = runTest {
        val g = graph()
        val dao = g.database.externalAgentChatDao
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val saved = huge()
        // Straight into the row, past the cap, as a save before it did.
        dao.setTranscript(id, saved.encode(), 7)
        val stored = assertNotNull(dao.transcriptBytes(id))
        assertTrue(stored > 2 * 1024 * 1024, "stored $stored bytes")
        assertFailsWith<IllegalStateException> { dao.get(id) }

        // What the chat screen calls: it must not throw, and shows every item.
        val session = assertNotNull(g.externalAgents.show(id))
        val shown = session.state.value.transcript.items
        assertEquals(saved.items.map { it.key }, shown.map { it.key })
        assertEquals(saved.items.filterIsInstance<ExternalItem.User>(), shown.filterIsInstance<ExternalItem.User>())

        // Stored small, before the agent's start can save anything: read whole again, as shown.
        assertTrue(assertNotNull(dao.transcriptBytes(id)) <= ExternalTranscriptCap.BUDGET_BYTES)
        assertEquals(shown, ExternalTranscript.decode(assertNotNull(dao.get(id)).transcript).items)

        // The newest are whole; the oldest say they were shortened, with their full text kept.
        assertEquals(saved.items.takeLast(ExternalTranscriptCap.RECENT_ITEMS).dropLast(1), shown.takeLast(ExternalTranscriptCap.RECENT_ITEMS).dropLast(1))
        val last = shown.last() as ExternalItem.Agent
        assertTrue(last.text.startsWith("START") && last.text.endsWith("END") && ExternalTranscriptCap.MARKER in last.text)
        val oldest = shown[1] as ExternalItem.Tool
        val full = assertNotNull(g.externalAgents.fullText(id, assertNotNull(oldest.shortened)))
        assertTrue(full.readText().endsWith("é菜".repeat(5_000) + " end 0"))
        assertNotNull(g.externalAgents.fullText(id, assertNotNull(last.shortened)))

        // The agent starts as usual, and what it saves stays under the cap.
        session.state.first { it.phase == ExternalPhase.Ready }
        assertTrue(assertNotNull(dao.transcriptBytes(id)) <= ExternalTranscriptCap.BUDGET_BYTES)
    }

    @Test
    fun `search and export read an oversized transcript without reading it whole`() = runTest {
        val g = graph()
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        g.database.externalAgentChatDao.setTranscript(id, huge().encode(), 7)

        val exported = assertNotNull(g.externalAgents.transcript(id))
        assertEquals(huge().items.size, exported.items.size)
        val hits = g.conversations.searchListed("café")
        assertEquals(listOf(id), hits.map { it.conversation.id })
    }

    @Test
    fun `capping an oversized row on open keeps its place in the lists`() = runTest {
        // Checked on the read path alone: once a session runs, its own saves move updatedAt as they should.
        val g = graph()
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val dao = g.database.externalAgentChatDao
        dao.setTranscript(id, huge().encode(), 7)
        val rows = ExternalTranscriptRows(dao, g.fullTexts, backgroundScope)

        val shown = assertNotNull(rows.initial(id, assertNotNull(dao.load(id))))

        assertEquals(huge().items.size, shown.items.size)
        assertTrue(assertNotNull(dao.transcriptBytes(id)) <= ExternalTranscriptCap.BUDGET_BYTES)
        assertEquals(7, assertNotNull(dao.get(id)).updatedAt)
    }

    @Test
    fun `opening an oversized chat when its full texts can't be written leaves the row whole`() = runTest {
        val g = graph()
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val dao = g.database.externalAgentChatDao
        dao.setTranscript(id, huge().encode(), 7)
        val before = assertNotNull(dao.transcriptBytes(id))
        // A file where the folder should be: every write fails, as on a full disk.
        val blocked = java.io.File.createTempFile("full-texts", ".blocked").apply { deleteOnExit() }
        val rows = ExternalTranscriptRows(dao, ExternalFullTexts(blocked, g.io), backgroundScope)

        val shown = assertNotNull(rows.initial(id, assertNotNull(dao.load(id))))

        assertEquals(before, dao.transcriptBytes(id), "not replaced by a copy whose long texts are gone")
        assertEquals(huge().items, shown.items)
    }

    @Test
    fun `a normal save when full texts can't be written still stores the capped row with its new turns`() = runTest {
        val g = graph()
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val dao = g.database.externalAgentChatDao
        val blocked = java.io.File.createTempFile("full-texts", ".blocked").apply { deleteOnExit() }
        val rows = ExternalTranscriptRows(dao, ExternalFullTexts(blocked, g.io), backgroundScope)

        val stored = rows.store(id, huge(), 9)

        val row = assertNotNull(dao.get(id))
        assertEquals(9, row.updatedAt)
        assertEquals(huge().items.map { it.key }, ExternalTranscript.decode(row.transcript).items.map { it.key })
        assertTrue(assertNotNull(dao.transcriptBytes(id)) <= ExternalTranscriptCap.BUDGET_BYTES)
        assertEquals(stored.items, ExternalTranscript.decode(row.transcript).items)
    }

    @Test
    fun `a save that was under way when the chat was deleted leaves no full texts behind`() = runTest {
        val g = graph()
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val real = g.database.externalAgentChatDao
        var deleted = false
        // The delete lands just after the save checked the chat is there: its row goes, then its full texts.
        val racing = object : dev.locus.core.database.ExternalAgentChatDao by real {
            override suspend fun transcriptBytes(id: String): Long? {
                if (deleted) return null
                val size = real.transcriptBytes(id)
                deleted = true
                g.fullTexts.delete(id)
                return size
            }
        }
        val rows = ExternalTranscriptRows(racing, g.fullTexts, backgroundScope)

        rows.store(id, huge(), 8)

        val folder = java.io.File(g.root, "agent-full-texts/$id")
        assertTrue(!folder.exists(), "left: ${folder.list()?.toList()}")
    }

    @Test
    fun `deleting the chat deletes its full texts`() = runTest {
        val g = graph()
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        g.database.externalAgentChatDao.setTranscript(id, huge().encode(), 7)
        val session = assertNotNull(g.externalAgents.open(id))
        val kept = assertNotNull(g.externalAgents.fullText(id, assertNotNull(session.state.value.transcript.items.last().shortened)))
        assertTrue(kept.isFile)

        g.externalAgents.delete(id)
        assertTrue(!kept.exists() && kept.parentFile?.exists() != true)
    }

    @Test
    fun `a read that comes back short fails instead of giving cut-off JSON`() = runTest {
        val g = graph()
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        g.database.externalAgentChatDao.setTranscript(id, huge().encode(), 7)
        val real = g.database.externalAgentChatDao
        // The second part never comes, as a row changed or a read that failed half way.
        val short = object : dev.locus.core.database.ExternalAgentChatDao by real {
            override suspend fun transcriptPart(id: String, start: Long, count: Int): ByteArray? = if (start == 1L) real.transcriptPart(id, start, count) else null
            override suspend fun load(id: String) = super<dev.locus.core.database.ExternalAgentChatDao>.load(id)
        }
        assertFailsWith<IllegalStateException> { short.load(id) }
    }

    @Test
    fun `a transcript that can't be read never opens empty and is never stored over`() = runTest {
        val g = graph()
        val dao = g.database.externalAgentChatDao
        val id = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        // From a newer version: an item of a kind this one doesn't know.
        val unreadable = """{"items":[{"type":"user","key":"u0","text":"Fix the café menu","at":1},{"type":"hologram","key":"x1"}],"next":2}"""
        dao.setTranscript(id, unreadable, 7)

        assertEquals(null, g.externalAgents.show(id), "shown as not found, the existing error state")
        assertEquals(null, g.externalAgents.transcript(id))
        assertTrue(g.conversations.searchListed("café").none { it.conversation.id == id })
        assertEquals(unreadable, assertNotNull(dao.get(id)).transcript)
    }
}
