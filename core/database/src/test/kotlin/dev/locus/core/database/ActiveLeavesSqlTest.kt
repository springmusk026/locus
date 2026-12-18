package dev.locus.core.database

import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals

/**
 * [ACTIVE_LEAVES] on a real SQLite: each of the user's chats with the message [MessageDao.leaf] picks (the active
 * leaf when it's one of the chat's messages, else the newest), never helpers, temporary, imported or empty chats.
 */
class ActiveLeavesSqlTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: Sqlite3

    @Before
    fun setUp() {
        Sqlite3.assumeAvailable()
        db = Sqlite3(tmp.newFile("locus.db"))
        db.run(ExportedSchema(24).createAll())
    }

    private fun chat(id: String, leaf: String? = null, hidden: Int = 0) = db.run(
        "INSERT INTO conversations (id, title, providerId, systemPrompt, createdAt, updatedAt, hidden, activeLeafId) " +
            "VALUES ('$id', 'Chat', NULL, '', 1, 2, $hidden, ${leaf?.let { "'$it'" } ?: "NULL"});",
    )

    private fun message(chat: String, id: String, role: String) = db.run(
        "INSERT INTO messages (id, conversationId, role, partsJson, createdAt) VALUES ('$id', '$chat', '$role', '[\"$id\"]', 1);",
    )

    @Test
    fun `each chat's shown leaf, the newest message when the leaf isn't the chat's`() {
        chat("branch", leaf = "b1")
        message("branch", "b1", "ASSISTANT")
        message("branch", "b2", "USER")
        chat("newest")
        message("newest", "n1", "USER")
        message("newest", "n2", "ASSISTANT")
        chat("stale", leaf = "n1")
        message("stale", "s1", "TOOL")
        chat("helper", hidden = 1)
        message("helper", "h1", "ASSISTANT")
        chat("empty")
        // An imported archive (ImportedChats ids), visible and ending on a reply: never read.
        chat("imported-claude-abc")
        message("imported-claude-abc", "i1", "ASSISTANT")

        val rows = db.rows("SELECT conversationId, role, partsJson FROM ($ACTIVE_LEAVES) ORDER BY conversationId;")
        assertEquals(listOf("branch|ASSISTANT|[\"b1\"]", "newest|ASSISTANT|[\"n2\"]", "stale|TOOL|[\"s1\"]"), rows)
    }
}
