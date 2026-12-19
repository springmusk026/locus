package dev.locus.core.database

import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals

/**
 * The reach-me outbox's queries ([OUTBOX_DUE], [OUTBOX_NEXT_DUE], [OUTBOX_PRUNE]) on a real SQLite with the v27 schema:
 * which rows are due, a stale send among them, when the next one is, and which settled rows go.
 */
class ReachMeOutboxSqlTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: Sqlite3

    @Before
    fun setUp() {
        Sqlite3.assumeAvailable()
        db = Sqlite3(tmp.newFile("locus.db"))
        db.run(ExportedSchema(27).createAll())
    }

    private fun row(id: String, state: String, nextAttemptAt: Long, updatedAt: Long, createdAt: Long = 0) = db.run(
        "INSERT INTO reach_me_outbox VALUES ('$id', 't', 'c', 'ntfy', NULL, 'Rain.', $createdAt, 999999, 1, $nextAttemptAt, '$state', NULL, $updatedAt);",
    )

    private fun due(now: Long, staleBefore: Long) =
        db.rows(OUTBOX_DUE.replace("SELECT *", "SELECT id").replace(":now", "$now").replace(":staleBefore", "$staleBefore") + ";")

    private fun nextDue(staleAfter: Long) = db.run(OUTBOX_NEXT_DUE.replace(":staleAfter", "$staleAfter") + ";")

    private fun ids() = db.rows("SELECT id FROM reach_me_outbox ORDER BY id;")

    @Test
    fun `queued rows due by now and sends stale at the bound are due, oldest first`() {
        row("late", "QUEUED", nextAttemptAt = 100, updatedAt = 0, createdAt = 3)
        row("early", "QUEUED", nextAttemptAt = 50, updatedAt = 0, createdAt = 1)
        row("later", "QUEUED", nextAttemptAt = 101, updatedAt = 0)
        row("stale", "SENDING", nextAttemptAt = 0, updatedAt = 40, createdAt = 2)
        row("sending", "SENDING", nextAttemptAt = 0, updatedAt = 41)
        row("done", "DELIVERED", nextAttemptAt = 0, updatedAt = 0)
        row("gone", "GAVE_UP", nextAttemptAt = 0, updatedAt = 0)
        assertEquals(listOf("early", "stale", "late"), due(now = 100, staleBefore = 40))
    }

    @Test
    fun `the next run is the earliest queued row or the moment a send goes stale, and none when nothing waits`() {
        row("done", "DELIVERED", nextAttemptAt = 5, updatedAt = 5)
        assertEquals("", nextDue(staleAfter = 300))
        row("queued", "QUEUED", nextAttemptAt = 900, updatedAt = 0)
        assertEquals("900", nextDue(staleAfter = 300))
        row("sending", "SENDING", nextAttemptAt = 0, updatedAt = 500)
        assertEquals("800", nextDue(staleAfter = 300))
        // The moment it's stale is the moment the due query takes it.
        assertEquals(listOf("sending"), due(now = 800, staleBefore = 800 - 300))
    }

    @Test
    fun `prune drops old delivered and given-up rows and never a waiting one`() {
        row("old-done", "DELIVERED", nextAttemptAt = 0, updatedAt = 10)
        row("new-done", "DELIVERED", nextAttemptAt = 0, updatedAt = 100)
        row("old-gone", "GAVE_UP", nextAttemptAt = 0, updatedAt = 10)
        row("new-gone", "GAVE_UP", nextAttemptAt = 0, updatedAt = 50)
        row("old-queued", "QUEUED", nextAttemptAt = 0, updatedAt = 1)
        row("old-sending", "SENDING", nextAttemptAt = 0, updatedAt = 1)
        db.run(OUTBOX_PRUNE.replace(":deliveredBefore", "100").replace(":gaveUpBefore", "50") + ";")
        assertEquals(listOf("new-done", "new-gone", "old-queued", "old-sending"), ids())
    }
}
