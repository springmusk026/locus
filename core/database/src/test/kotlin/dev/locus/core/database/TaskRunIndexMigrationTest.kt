package dev.locus.core.database

import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The v27 → v28 migration (#719): `task_runs` gets indices on `endedAt` and `startedAt`, so [OPEN_TASK_RUNS] (run at
 * every start to close runs the app was killed in) and [AGENT_SPEND] (coding agents' cost over a period) search them
 * instead of scanning every run. Nothing else changes.
 */
class TaskRunIndexMigrationTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: Sqlite3

    @Before
    fun setUp() {
        Sqlite3.assumeAvailable()
        db = Sqlite3(tmp.newFile("locus.db"))
        db.run(ExportedSchema(27).createAll())
        db.run(
            "INSERT INTO conversations (id, title, providerId, systemPrompt, createdAt, updatedAt) VALUES ('c', 'Chat', NULL, 'prompt', 1, 2);" +
                "INSERT INTO external_agent_chats (conversationId, agentId, hostId, acpSessionId, cwd, transcript, createdAt, updatedAt) " +
                "VALUES ('c', 'claude-code', NULL, NULL, '/w', '[]', 3, 3);" +
                "INSERT INTO task_runs (id, conversationId, startedAt, endedAt, outcome, cost, currency) VALUES " +
                "('old', 'c', 10, 20, 'done', 0.5, 'USD'), ('new', 'c', 30, 40, 'done', 0.25, 'USD'), ('open', 'c', 50, NULL, NULL, NULL, NULL);",
        )
    }

    private fun migrate() = db.run(MIGRATE_27_28)

    private fun plan(sql: String) = db.rows("EXPLAIN QUERY PLAN $sql;")

    private val spendSince25 = AGENT_SPEND.replace(":from", "25")

    @Test
    fun `before the indices both queries scan every run, after them they search an index`() {
        assertTrue(plan(OPEN_TASK_RUNS).any { it.contains("SCAN task_runs") }, plan(OPEN_TASK_RUNS).joinToString("\n"))
        assertTrue(plan(spendSince25).any { it.contains("SCAN r") }, plan(spendSince25).joinToString("\n"))
        migrate()
        val open = plan(OPEN_TASK_RUNS)
        assertTrue(open.any { it.contains("SEARCH task_runs USING INDEX index_task_runs_endedAt") }, open.joinToString("\n"))
        assertFalse(open.any { it.contains("SCAN") }, open.joinToString("\n"))
        val spend = plan(spendSince25)
        assertTrue(spend.any { it.contains("SEARCH r USING INDEX index_task_runs_startedAt") }, spend.joinToString("\n"))
        assertFalse(spend.any { it.contains("SCAN") }, spend.joinToString("\n"))
    }

    @Test
    fun `both queries return what they did before`() {
        val queries = "$OPEN_TASK_RUNS;\n$spendSince25;"
        val before = db.run(queries)
        migrate()
        assertEquals(before, db.run(queries))
        assertEquals(listOf("open|c|50||||||"), db.rows("$OPEN_TASK_RUNS;"))
        assertEquals("claude-code|USD|0.25|1", db.run("$spendSince25;"))
    }

    @Test
    fun `the schema matches a fresh v28 database, with Room's index names, and keeps every run`() {
        val runs = "SELECT * FROM task_runs ORDER BY id;"
        val before = db.run(runs)
        migrate()
        assertEquals(before, db.run(runs))
        val fresh = Sqlite3(tmp.newFile("fresh.db")).apply { run(ExportedSchema(28).createAll()) }
        val indices = "SELECT name, sql FROM sqlite_master WHERE type = 'index' AND name NOT LIKE 'sqlite_%' ORDER BY name;"
        assertEquals(fresh.run(indices), db.run(indices))
        val names = db.rows("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'task_runs' AND name NOT LIKE 'sqlite_%' ORDER BY name;")
        assertEquals(listOf("index_task_runs_conversationId", "index_task_runs_endedAt", "index_task_runs_startedAt"), names)
        // Run twice (IF NOT EXISTS), as a retried migration would: nothing fails, nothing doubles.
        migrate()
        assertEquals(names, db.rows("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'task_runs' AND name NOT LIKE 'sqlite_%' ORDER BY name;"))
    }

    companion object {
        val MIGRATE_27_28 = TaskRunIndexMigration.STATEMENTS.joinToString(";\n", postfix = ";")
    }
}
