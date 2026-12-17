package dev.locus.core.data.backup

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.locus.core.data.tasks.triggers.TriggerState
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A restore starts each event trigger over from the restore (#537): the backup's cursors are where the tasks stood
 * when it was made, and keeping them would run every ntfy message and mail handled since then again. On real
 * databases made with the bundled SQLite the app ships.
 */
class RestoredTriggersTest {
    @get:Rule val tmp = TemporaryFolder()

    private val driver = BundledSQLiteDriver()
    private val now = 1_765_000_000_000L

    private fun database(withTriggers: Boolean): File {
        val file = File(tmp.newFolder(), "locus.db")
        val c = driver.open(file.path)
        try {
            c.execSQL("PRAGMA journal_mode = WAL")
            if (withTriggers) {
                c.execSQL("CREATE TABLE scheduled_tasks (id TEXT PRIMARY KEY NOT NULL, title TEXT NOT NULL, triggerJson TEXT, triggerStateJson TEXT)")
                c.execSQL(
                    "INSERT INTO scheduled_tasks VALUES " +
                        "('ntfy', 'Alerts', '{\"source\":\"NTFY\",\"topicUrl\":\"https://ntfy.example/t\"}', '{\"cursor\":\"Ab12\",\"health\":\"OK\"}'), " +
                        "('mail', 'Inbox', '{\"source\":\"MAIL\"}', '{\"cursor\":\"7:120\"}'), " +
                        "('cal', 'Standup', '{\"source\":\"CALENDAR\"}', '{\"handled\":[\"1:5\"]}'), " +
                        "('plain', 'Weather', NULL, NULL)",
                )
            } else {
                c.execSQL("CREATE TABLE scheduled_tasks (id TEXT PRIMARY KEY NOT NULL, title TEXT NOT NULL)")
                c.execSQL("INSERT INTO scheduled_tasks VALUES ('plain', 'Weather')")
            }
        } finally {
            c.close()
        }
        return file
    }

    private fun states(file: File): Map<String, String?> {
        val c = driver.open(file.path)
        try {
            return c.prepare("SELECT id, triggerStateJson FROM scheduled_tasks").use { s ->
                buildMap { while (s.step()) put(s.getText(0), if (s.isNull(1)) null else s.getText(1)) }
            }
        } finally {
            c.close()
        }
    }

    @Test
    fun `each trigger starts over from the restore, nothing else changes`() {
        val db = database(withTriggers = true)
        assertEquals(3, RestoredTriggers(driver).restart(db, now))
        val s = states(db)
        // ntfy: from the restore's time (ntfy's `since` takes seconds), so messages since the backup aren't fetched again.
        assertEquals((now / 1000).toString(), TriggerState.fromJson(s["ntfy"]).cursor)
        // Mail: no cursor, so the next check takes the newest message as its starting point.
        assertNull(TriggerState.fromJson(s["mail"]).cursor)
        // Calendar: what it handled is kept, and nothing due before the restore runs.
        val cal = TriggerState.fromJson(s["cal"])
        assertEquals(listOf("1:5"), cal.handled)
        assertEquals(now, cal.notBefore)
        assertNull(s["plain"])
        listOf("-wal", "-shm", "-journal").forEach { assertEquals(false, File(db.path + it).exists(), it) }
    }

    @Test
    fun `a backup from before triggers is left as it was`() {
        val db = database(withTriggers = false)
        val before = db.readBytes()
        assertEquals(0, RestoredTriggers(driver).restart(db, now))
        assertContentEquals(before, db.readBytes())
    }
}
