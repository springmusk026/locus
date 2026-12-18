package dev.locus.core.database

import dev.locus.core.database.Sqlite3.Companion.literal
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals

/**
 * On a real SQLite with the current schema: [CHAT_TREE] and [ORPHAN_HELPERS], the helper chats a delete takes with a
 * chat (#532), and [PRUNE_EVENTS], which never drops an event whose run hasn't ended (#564).
 */
class ChatTreeSqlTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: Sqlite3

    @Before
    fun setUp() {
        Sqlite3.assumeAvailable()
        db = Sqlite3(tmp.newFile("locus.db"))
        db.run(ExportedSchema(23).createAll())
    }

    private fun chat(id: String, parent: String? = null) = db.run(
        "INSERT INTO conversations (id, title, providerId, systemPrompt, createdAt, updatedAt, hidden, parentConversationId) " +
            "VALUES ('$id', '$id', NULL, '', 1, 1, ${if (parent == null) 0 else 1}, ${parent?.let(::literal) ?: "NULL"});",
    )

    private fun ids(sql: String) = db.rows("$sql ORDER BY id;")

    @Test
    fun `a chat's tree is the chat and its helpers at any depth, nothing else`() {
        chat("root")
        chat("a", "root")
        chat("b", "root")
        chat("a1", "a")
        chat("a1x", "a1")
        chat("other")
        chat("other-helper", "other")
        assertEquals(listOf("a", "a1", "a1x", "b", "root"), ids(CHAT_TREE.replace(":id", literal("root"))))
        assertEquals(listOf("a1", "a1x"), ids(CHAT_TREE.replace(":id", literal("a1"))))
        // A chat that's gone has no tree.
        assertEquals(emptyList(), ids(CHAT_TREE.replace(":id", literal("gone"))))
    }

    @Test
    fun `rows that point at each other don't loop`() {
        chat("x", "y")
        chat("y", "x")
        assertEquals(listOf("x", "y"), ids(CHAT_TREE.replace(":id", literal("x"))))
    }

    @Test
    fun `orphans are helpers whose parent is gone, with their own helpers`() {
        chat("alive")
        chat("kept", "alive")
        chat("orphan", "deleted")
        chat("orphan-child", "orphan")
        assertEquals(listOf("orphan", "orphan-child"), ids(ORPHAN_HELPERS))
    }

    private fun event(id: String, receivedAt: Long, decision: String, outcome: String? = null) = db.run(
        "INSERT INTO trigger_events (id, taskId, source, receivedAt, title, payload, decision, detail, conversationId, outcome) " +
            "VALUES ('$id', 't', 'NTFY', $receivedAt, '$id', '', '$decision', NULL, NULL, ${outcome?.let(::literal) ?: "NULL"});",
    )

    @Test
    fun `pruning keeps the newest events and every event whose run hasn't ended`() {
        db.run("INSERT INTO scheduled_tasks (id, title, prompt, intervalMinutes, enabled, createdAt) VALUES ('t', 'Mail', 'Sort it', 60, 1, 0);")
        event("fired-waiting", 1, "FIRED")
        event("fired-done", 2, "FIRED", outcome = "DONE")
        event("old-miss", 3, "NO_MATCH")
        event("test-waiting", 4, "TEST")
        event("new-1", 5, "NO_MATCH")
        event("new-2", 6, "NO_MATCH")
        db.run(PRUNE_EVENTS.replace(":taskId", literal("t")).replace(":keep", "2") + ";")
        assertEquals(listOf("fired-waiting", "new-1", "new-2", "test-waiting"), db.rows("SELECT id FROM trigger_events ORDER BY id;"))
    }
}
