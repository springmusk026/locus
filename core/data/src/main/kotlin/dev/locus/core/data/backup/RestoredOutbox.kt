package dev.locus.core.data.backup

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READWRITE
import androidx.sqlite.execSQL
import dev.locus.core.database.CLEAR_RESTORED_OUTBOX
import java.io.File

/**
 * Before a restored database is swapped in: its reach-me outbox is emptied (docs/design/reach-me-channels.md, "Outbox").
 * A backup copies the whole database file, and the results it holds as waiting were for the phone and the moment it
 * was made: sent from the phone it's restored on, a day or a month later, they'd be old news, or go out twice. A backup
 * from before the outbox has no such table and is left alone. It runs on the staged copy, like [RestoredProposals].
 */
class RestoredOutbox(private val driver: BundledSQLiteDriver = BundledSQLiteDriver()) {
    /** Empties [file]'s outbox; returns how many rows it held. Nothing is written when it's empty. */
    fun clear(file: File): Int {
        val connection = driver.open(file.path, SQLITE_OPEN_READWRITE)
        return try {
            connection.execSQL("PRAGMA trusted_schema = OFF")
            val hasTable = connection.prepare("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'reach_me_outbox'").use { it.step(); it.getLong(0) > 0 }
            val rows = if (hasTable) connection.prepare("SELECT COUNT(*) FROM reach_me_outbox").use { it.step(); it.getLong(0).toInt() } else 0
            if (rows > 0) connection.execSQL(CLEAR_RESTORED_OUTBOX)
            rows
        } finally {
            connection.close()
            // As in RestoredDatabaseCheck: nothing beside the staged database may be swapped in with it.
            listOf("-wal", "-shm", "-journal").forEach { File(file.path + it).delete() }
        }
    }
}
