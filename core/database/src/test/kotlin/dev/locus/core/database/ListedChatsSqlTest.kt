package dev.locus.core.database

import dev.locus.core.database.Sqlite3.Companion.literal
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals

/**
 * The queries that put external-agent chats in the user's lists (docs/design/unified-agent-chats.md), on a real
 * SQLite with the current schema: [OBSERVE_LISTED] (visible chats plus agent chats, never helpers or temporary
 * chats), [EXTERNAL_EMPTY_IDS] (agent chats with no user item in the transcript, through JSON1) and
 * [EXTERNAL_SEARCH_TEXT].
 */
class ListedChatsSqlTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: Sqlite3

    @Before
    fun setUp() {
        Sqlite3.assumeAvailable()
        db = Sqlite3(tmp.newFile("locus.db"))
        db.run(ExportedSchema(25).createAll())
    }

    private fun chat(id: String, hidden: Int, updatedAt: Long, type: String? = null, parent: String? = null, pinned: Int = 0) = db.run(
        "INSERT INTO conversations (id, title, providerId, systemPrompt, createdAt, updatedAt, pinned, hidden, agentType, parentConversationId) " +
            "VALUES ('$id', 'Chat $id', NULL, '', 1, $updatedAt, $pinned, $hidden, ${type?.let(::literal) ?: "NULL"}, ${parent?.let(::literal) ?: "NULL"});",
    )

    private fun external(id: String, transcript: String, updatedAt: Long = 2) = db.run(
        "INSERT INTO external_agent_chats VALUES ('$id', 'codex-acp', NULL, '/workspace', NULL, ${literal(transcript)}, 1, $updatedAt);",
    )

    private fun ids(sql: String) =
        db.rows(sql.replace("SELECT $LIST_COLUMNS", "SELECT id").replace("SELECT *", "SELECT id").let { if (it.trimEnd().endsWith(";")) it else "$it;" })

    @Test
    fun `listed has the visible chats and agent chats, pinned first, never helpers or temporary chats`() {
        chat("own", hidden = 0, updatedAt = 10)
        chat("pinned", hidden = 0, updatedAt = 1, pinned = 1)
        chat("helper", hidden = 1, updatedAt = 50, type = "explore", parent = "own")
        chat("temporary", hidden = 1, updatedAt = 40)
        chat("agent", hidden = 1, updatedAt = 30, type = "external-agent")
        external("agent", "{}")
        // Marked as an agent chat but without its row (half-written, or its row gone): not listed.
        chat("orphan", hidden = 1, updatedAt = 20, type = "external-agent")
        assertEquals(listOf("pinned", "agent", "own"), ids(OBSERVE_LISTED))
    }

    @Test
    fun `lists read every column but the system prompt, which comes back empty`() {
        chat("own", hidden = 0, updatedAt = 10)
        db.run("UPDATE conversations SET systemPrompt = 'You are Locus. A long frozen prompt.', modelOverride = 'm', projectId = 'p' WHERE id = 'own';")
        val columns = db.rows("SELECT name FROM pragma_table_info('conversations');")
        assertEquals(columns, LIST_COLUMNS.split(",").map { it.trim().substringAfter(" AS ") })
        val full = db.run("SELECT * FROM conversations WHERE id = 'own';").split("|")
        val listed = db.run("${OBSERVE_LISTED.substringBefore(" WHERE")} WHERE id = 'own';").split("|")
        val prompt = columns.indexOf("systemPrompt")
        assertEquals("You are Locus. A long frozen prompt.", full[prompt])
        assertEquals("", listed[prompt])
        assertEquals(full.filterIndexed { i, _ -> i != prompt }, listed.filterIndexed { i, _ -> i != prompt })
    }

    @Test
    fun `an agent chat is empty until its transcript has a user item`() {
        listOf("none", "items", "said", "moved", "replayed").forEach { chat(it, hidden = 1, updatedAt = 2, type = "external-agent") }
        // kotlinx leaves out default values: a new chat's transcript has no items at all.
        external("none", "{}")
        external("items", """{"items":[{"type":"notice","key":"n0","kind":"NEW_SESSION"},{"type":"agent","key":"a1","text":"\"type\":\"user\""}],"next":2}""")
        external("said", """{"items":[{"type":"user","key":"u0","text":"Fix the build","at":5}],"next":1}""")
        external("moved", """{"items":[{"type":"handoff","key":"m0","chatId":"said","from":true,"note":"x"}],"next":1}""")
        external("replayed", """{"items":[{"type":"agent","key":"a0","text":"hi"},{"type":"user","key":"u1","text":"go on","at":0}],"next":2}""")
        assertEquals(listOf("items", "none"), db.rows("$EXTERNAL_EMPTY_IDS ORDER BY conversationId;"))
        // One that isn't JSON counts as written, and the others are still answered.
        chat("damaged", hidden = 1, updatedAt = 2, type = "external-agent")
        external("damaged", """{"items":[{"type":"us""")
        assertEquals(listOf("items", "none"), db.rows("$EXTERNAL_EMPTY_IDS ORDER BY conversationId;"))
    }

    @Test
    fun `transcript search finds the lowered text, newest first`() {
        listOf("a", "b", "c").forEach { chat(it, hidden = 1, updatedAt = 2, type = "external-agent") }
        external("a", """{"items":[{"type":"user","key":"u0","text":"Flaky Gradle cache","at":1}]}""", updatedAt = 1)
        external("b", """{"items":[{"type":"agent","key":"a0","text":"The gradle daemon died"}]}""", updatedAt = 3)
        external("c", """{"items":[{"type":"user","key":"u0","text":"Lisbon trip","at":1}]}""", updatedAt = 2)
        fun search(folded: String) = db.rows(EXTERNAL_SEARCH_TEXT.replace(":folded", literal(folded)) + ";")
        assertEquals(listOf("b", "a"), search("gradle"))
        // SQLite can't fold accents or other alphabets, so a transcript with any passes for the caller to match.
        chat("d", hidden = 1, updatedAt = 2, type = "external-agent")
        external("d", """{"items":[{"type":"user","key":"u0","text":"Über café","at":1}]}""", updatedAt = 4)
        assertEquals(listOf("d"), search("cafe"))
        assertEquals(listOf("d", "c"), search("lisbon"))
    }
}
