package dev.locus.core.database

import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The v26 → v27 migration (the reach-me outbox, docs/design/reach-me-channels.md, "Outbox"): a new `reach_me_outbox`
 * table with its two indices, run the way Room runs it ([ReachMeOutboxMigration]'s statements). Nothing existing changes.
 */
class ReachMeOutboxMigrationTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: Sqlite3

    @Before
    fun setUp() {
        Sqlite3.assumeAvailable()
        db = Sqlite3(tmp.newFile("locus.db"))
        db.run(ExportedSchema(26).createAll())
    }

    private fun shape(table: String) =
        "SELECT name, type, \"notnull\", CASE WHEN dflt_value = 'NULL' THEN NULL ELSE dflt_value END, pk FROM pragma_table_info('$table');"
    private fun indices(table: String) = "SELECT name, sql FROM sqlite_master WHERE type = 'index' AND tbl_name = '$table' AND name NOT LIKE 'sqlite_%' ORDER BY name;"
    private fun foreignKeys(table: String) = "SELECT \"table\", \"from\", \"to\", on_delete FROM pragma_foreign_key_list('$table');"

    private val existing = "SELECT * FROM conversations; SELECT id, conversationId, role, partsJson, createdAt FROM messages; SELECT * FROM scheduled_tasks;"

    private fun seed() = db.run(
        "INSERT INTO conversations (id, title, providerId, systemPrompt, createdAt, updatedAt, runOfTaskId) VALUES ('c', 'Scheduled: Inbox · 1 May', 'p', 'prompt', 1, 2, 't');" +
            "INSERT INTO messages (id, conversationId, role, partsJson, createdAt) VALUES ('m', 'c', 'ASSISTANT', '[]', 3);" +
            "INSERT INTO scheduled_tasks (id, title, prompt, intervalMinutes, enabled, createdAt, lastRunAt, lastConversationId, lastSummary) " +
            "VALUES ('t', 'Inbox', 'Check', 60, 1, 1, 5, 'c', 'Two new mails.');",
    )

    @Test
    fun `the schema matches a fresh v27 database and keeps every row`() {
        seed()
        val before = db.run(existing)
        db.run(MIGRATE_26_27)
        val fresh = Sqlite3(tmp.newFile("fresh.db")).apply { run(ExportedSchema(27).createAll()) }
        val tables = "SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name;"
        assertEquals(fresh.rows(tables), db.rows(tables))
        for (table in fresh.rows(tables)) {
            assertEquals(fresh.run(shape(table)), db.run(shape(table)), table)
            assertEquals(fresh.run(indices(table)), db.run(indices(table)), table)
            assertEquals(fresh.run(foreignKeys(table)), db.run(foreignKeys(table)), table)
        }
        assertEquals(before, db.run(existing))
        assertEquals("0", db.run("SELECT COUNT(*) FROM reach_me_outbox;"))
        assertEquals("ok", db.run("PRAGMA integrity_check;"))
    }

    @Test
    fun `the table has the outbox's columns, no defaults and no foreign key`() {
        db.run(MIGRATE_26_27)
        assertEquals(
            listOf(
                "id|TEXT|1||1", "taskId|TEXT|1||0", "conversationId|TEXT|1||0", "channel|TEXT|1||0", "title|TEXT|0||0", "body|TEXT|1||0",
                "createdAt|INTEGER|1||0", "expiresAt|INTEGER|1||0", "attempts|INTEGER|1||0", "nextAttemptAt|INTEGER|1||0", "state|TEXT|1||0",
                "lastError|TEXT|0||0", "updatedAt|INTEGER|1||0",
            ),
            db.rows(shape("reach_me_outbox")),
        )
        assertEquals(
            listOf("index_reach_me_outbox_state_nextAttemptAt", "index_reach_me_outbox_taskId"),
            db.rows("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'reach_me_outbox' AND name NOT LIKE 'sqlite_%' ORDER BY name;"),
        )
        assertEquals("", db.run(foreignKeys("reach_me_outbox")))
    }

    @Test
    fun `a queued row outlives its run chat, and every column is required but the title and error`() {
        seed()
        db.run(MIGRATE_26_27)
        db.run(
            "INSERT INTO reach_me_outbox VALUES ('o', 't', 'c', 'Telegram', NULL, 'Two new mails.', 10, 100, 1, 70, 'QUEUED', 'HTTP 502', 10);" +
                "DELETE FROM conversations WHERE id = 'c';",
        )
        assertEquals("o|t|c|Telegram||Two new mails.|10|100|1|70|QUEUED|HTTP 502|10", db.run("SELECT * FROM reach_me_outbox;"))
        assertFailsWith<IllegalStateException> {
            db.run("INSERT INTO reach_me_outbox (id, taskId, conversationId, channel, createdAt, expiresAt, attempts, nextAttemptAt, state, updatedAt) VALUES ('p', 't', 'c', 'ntfy', 1, 2, 1, 1, 'QUEUED', 1);")
        }
    }

    @Test
    fun `the task-for-chat query finds the chat's own task, then the task that ran in it`() {
        seed()
        db.run(MIGRATE_26_27)
        fun taskFor(chat: String) = db.run(TASK_FOR_CHAT.replace(":conversationId", Sqlite3.literal(chat)) + ";")
        assertEquals("t", taskFor("c"))
        db.run(
            "INSERT INTO conversations (id, title, providerId, systemPrompt, createdAt, updatedAt) VALUES ('d', 'Event: Inbox · 2 May', 'p', 'prompt', 1, 2);" +
                "UPDATE scheduled_tasks SET runConversationId = 'd' WHERE id = 't';",
        )
        assertEquals("t", taskFor("d"))
        assertEquals("", taskFor("nowhere"))
    }

    companion object {
        val MIGRATE_26_27 = ReachMeOutboxMigration.STATEMENTS.joinToString(";\n", postfix = ";")
    }
}
