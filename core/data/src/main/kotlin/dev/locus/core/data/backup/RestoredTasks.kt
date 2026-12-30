package dev.locus.core.data.backup

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READWRITE
import androidx.sqlite.execSQL
import java.io.File

/**
 * The scheduled and event tasks of a restored database, which start runs on their own: off until the user switches them
 * on, unless they chose to restore the backup's permissions (docs/design/backup.md, "Permissions in a backup"). It runs
 * on the staged copy, with the bundled SQLite Room uses, like [RestoredTriggers].
 */
class RestoredTasks(private val driver: BundledSQLiteDriver = BundledSQLiteDriver()) {
    /** The ids of [file]'s tasks that are on; none for a database from before tasks. */
    fun on(file: File): List<String> = file.open { if (hasTasks()) enabled() else emptyList() }

    /** Switches off every task in [file]. Fails when one stays on. */
    fun hold(file: File) = file.open {
        if (!hasTasks()) return@open
        execSQL("UPDATE scheduled_tasks SET enabled = 0")
        check(enabled().isEmpty()) { "A restored task couldn't be switched off" }
    }

    /** Switches [ids] on again in [file], after an earlier try of the same restore held them. */
    fun release(file: File, ids: List<String>) = file.open {
        if (ids.isEmpty()) return@open
        prepare("UPDATE scheduled_tasks SET enabled = 1 WHERE id = ?").use { s ->
            ids.forEach { id ->
                s.bindText(1, id)
                s.step()
                s.reset()
            }
        }
    }

    private fun SQLiteConnection.enabled(): List<String> =
        prepare("SELECT id FROM scheduled_tasks WHERE enabled != 0").use { s -> buildList { while (s.step()) add(s.getText(0)) } }

    private fun SQLiteConnection.hasTasks(): Boolean =
        prepare("SELECT 1 FROM pragma_table_info('scheduled_tasks') WHERE name = 'enabled'").use { it.step() }

    private fun <T> File.open(block: SQLiteConnection.() -> T): T {
        val connection = driver.open(path, SQLITE_OPEN_READWRITE)
        try {
            connection.execSQL("PRAGMA trusted_schema = OFF")
            return connection.block()
        } finally {
            connection.close()
            // As in RestoredDatabaseCheck: nothing beside the staged database may be swapped in with it.
            listOf("-wal", "-shm", "-journal").forEach { File(path + it).delete() }
        }
    }
}
