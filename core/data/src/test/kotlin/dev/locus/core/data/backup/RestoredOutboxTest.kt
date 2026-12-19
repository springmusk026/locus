package dev.locus.core.data.backup

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * A restore never brings back results waiting in the reach-me outbox (docs/design/reach-me-channels.md, "Outbox"): they
 * were the backed-up phone's, at the time of the backup. The staged database's outbox is emptied and nothing else
 * changes; a backup from before the outbox is left byte for byte as it was.
 */
class RestoredOutboxTest {
    @get:Rule val tmp = TemporaryFolder()

    private val driver = BundledSQLiteDriver()

    private fun database(withOutbox: Boolean): File {
        val file = File(tmp.newFolder(), "locus.db")
        val c = driver.open(file.path)
        try {
            c.execSQL("PRAGMA journal_mode = WAL")
            c.execSQL("CREATE TABLE scheduled_tasks (id TEXT PRIMARY KEY NOT NULL)")
            c.execSQL("INSERT INTO scheduled_tasks VALUES ('t')")
            if (withOutbox) {
                c.execSQL("CREATE TABLE reach_me_outbox (id TEXT PRIMARY KEY NOT NULL, taskId TEXT NOT NULL, channel TEXT NOT NULL, state TEXT NOT NULL)")
                c.execSQL("INSERT INTO reach_me_outbox VALUES ('a', 't', 'Telegram', 'QUEUED'), ('b', 't', 'ntfy', 'GAVE_UP')")
            }
        } finally {
            c.close()
        }
        return file
    }

    private fun count(file: File, table: String): Long {
        val c = driver.open(file.path)
        try {
            return c.prepare("SELECT COUNT(*) FROM $table").use { it.step(); it.getLong(0) }
        } finally {
            c.close()
        }
    }

    @Test
    fun `a backup's queued results are dropped, and nothing else`() {
        val db = database(withOutbox = true)
        assertEquals(2, RestoredOutbox(driver).clear(db))
        assertEquals(0, count(db, "reach_me_outbox"))
        assertEquals(1, count(db, "scheduled_tasks"))
        listOf("-wal", "-shm", "-journal").forEach { assertEquals(false, File(db.path + it).exists(), it) }
        assertEquals(0, RestoredOutbox(driver).clear(db))
    }

    @Test
    fun `a backup from before the outbox is left as it was`() {
        val db = database(withOutbox = false)
        val before = db.readBytes()
        assertEquals(0, RestoredOutbox(driver).clear(db))
        assertContentEquals(before, db.readBytes())
    }
}
