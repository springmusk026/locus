package dev.locus.core.database

import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The v23 → v24 migration: `messages` gets an index on `createdAt`, so [MESSAGE_STATS] (the usage widget and
 * Insights, re-run on every message write) reads only its window instead of every message, `rawPayload` and all.
 * All time ([MESSAGE_STATS_ALL]) keeps reading the table in order, which beats a lookup per row through the index.
 */
class MessageStatsIndexTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: Sqlite3

    @Before
    fun setUp() {
        Sqlite3.assumeAvailable()
        db = Sqlite3(tmp.newFile("locus.db"))
        db.run(ExportedSchema(23).createAll())
        db.run("INSERT INTO conversations (id, title, providerId, systemPrompt, createdAt, updatedAt) VALUES ('c', 'Chat', NULL, 'prompt', 1, 2);")
        // Out of seq order on purpose: the stats come back in seq order, not by time.
        listOf(3 to 20, 1 to 10, 2 to 30).forEach { (n, at) ->
            db.run(
                "INSERT INTO messages (seq, id, conversationId, role, partsJson, createdAt, parentId) " +
                    "VALUES ($n, 'm$n', 'c', 'ASSISTANT', '[]', $at, ${if (n == 1) "NULL" else "'m1'"});",
            )
        }
    }

    /** What Room runs to go from 23 to 24 (see the generated LocusDatabase_AutoMigration_23_24_Impl). */
    private fun migrate() = db.run(MIGRATE_23_24)

    private fun plan() = db.rows("EXPLAIN QUERY PLAN " + MESSAGE_STATS.replace(":since", "15") + ";")

    @Test
    fun `before the index the stats scan every message, after it they search the window`() {
        assertTrue(plan().any { it.contains("SCAN m") }, plan().joinToString("\n"))
        migrate()
        val after = plan()
        assertTrue(after.any { it.contains("SEARCH m USING INDEX index_messages_createdAt") }, after.joinToString("\n"))
        assertFalse(after.any { it.contains("SCAN m") }, after.joinToString("\n"))
    }

    @Test
    fun `the stats read the same rows in the same order`() {
        val stats = "SELECT conversationId, role, createdAt, parentCreatedAt FROM (${MESSAGE_STATS.replace(":since", "15")});"
        val before = db.run(stats)
        migrate()
        assertEquals(before, db.run(stats))
        assertEquals(listOf("c|ASSISTANT|30|10", "c|ASSISTANT|20|10"), db.rows(stats))
    }

    @Test
    fun `all time reads the table in seq order without a sort, and returns what the windowed query does`() {
        migrate()
        val plan = db.rows("EXPLAIN QUERY PLAN $MESSAGE_STATS_ALL;")
        assertTrue(plan.any { it.contains("SCAN m") }, plan.joinToString("\n"))
        assertFalse(plan.any { it.contains("index_messages_createdAt") }, plan.joinToString("\n"))
        assertFalse(plan.any { it.contains("TEMP B-TREE") }, plan.joinToString("\n"))
        // A fork copy is left out by both.
        db.run("INSERT INTO messages (seq, id, conversationId, role, partsJson, createdAt, copiedFrom) VALUES (4, 'm4', 'c', 'ASSISTANT', '[]', 40, 'm3');")
        assertEquals(db.rows(MESSAGE_STATS.replace(":since", "0") + ";"), db.rows("$MESSAGE_STATS_ALL;"))
        assertEquals(3, db.rows("$MESSAGE_STATS_ALL;").size)
    }

    @Test
    fun `the schema matches a fresh v24 database and keeps every message`() {
        val messages = "SELECT seq, id, createdAt FROM messages ORDER BY seq;"
        val before = db.run(messages)
        migrate()
        assertEquals(before, db.run(messages))
        val fresh = Sqlite3(tmp.newFile("fresh.db")).apply { run(ExportedSchema(24).createAll()) }
        val indexes = "SELECT name, sql FROM sqlite_master WHERE type = 'index' AND tbl_name = 'messages' ORDER BY name;"
        assertEquals(fresh.run(indexes), db.run(indexes))
    }

    companion object {
        const val MIGRATE_23_24 = "CREATE INDEX IF NOT EXISTS `index_messages_createdAt` ON `messages` (`createdAt`);"
    }
}
