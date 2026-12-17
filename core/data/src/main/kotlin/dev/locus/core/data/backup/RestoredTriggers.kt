package dev.locus.core.data.backup

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READWRITE
import androidx.sqlite.execSQL
import dev.locus.core.data.tasks.triggers.TriggerState
import dev.locus.core.model.TaskTrigger
import java.io.File

/**
 * Before a restored database is swapped in: each event-triggered task starts over from the restore
 * (docs/design/backup.md, "Restore"). A backup is a snapshot, and its trigger cursors are where the tasks
 * stood then: kept, the first check after the restore would hand every ntfy message and mail since the
 * backup to the task again, starting runs for events that were handled already. [TriggerState.restarted]
 * moves each cursor to [now] instead. A backup from before triggers has no such column and is left alone.
 * It runs on the staged copy, with the bundled SQLite Room uses, like [RestoredProposals].
 */
class RestoredTriggers(private val driver: BundledSQLiteDriver = BundledSQLiteDriver()) {
    /** Restarts [file]'s triggers at [now]; returns how many tasks it changed. Nothing is written when none has a trigger. */
    fun restart(file: File, now: Long): Int {
        val connection = driver.open(file.path, SQLITE_OPEN_READWRITE)
        try {
            connection.execSQL("PRAGMA trusted_schema = OFF")
            val changes = if (connection.hasTriggerColumns()) connection.restarted(now) else emptyList()
            if (changes.isNotEmpty()) connection.write(changes)
            return changes.size
        } finally {
            // Closing with the transaction still open (a failed write) rolls it back.
            connection.close()
            // As in RestoredDatabaseCheck: nothing beside the staged database may be swapped in with it.
            listOf("-wal", "-shm", "-journal").forEach { File(file.path + it).delete() }
        }
    }

    /** Each task with a trigger, with its state started over at [now]. */
    private fun SQLiteConnection.restarted(now: Long): List<Pair<String, String>> {
        val rows = prepare("SELECT id, triggerJson, triggerStateJson FROM scheduled_tasks WHERE triggerJson IS NOT NULL").use { s ->
            buildList { while (s.step()) add(Triple(s.getText(0), s.getText(1), if (s.isNull(2)) null else s.getText(2))) }
        }
        return rows.mapNotNull { (id, triggerJson, stateJson) ->
            val trigger = TaskTrigger.fromJson(triggerJson) ?: return@mapNotNull null
            id to TriggerState.fromJson(stateJson).restarted(trigger.source, now).toJson()
        }
    }

    /** Writes [changes] in one transaction. */
    private fun SQLiteConnection.write(changes: List<Pair<String, String>>) {
        execSQL("BEGIN")
        prepare("UPDATE scheduled_tasks SET triggerStateJson = ? WHERE id = ?").use { s ->
            changes.forEach { (id, state) ->
                s.bindText(1, state)
                s.bindText(2, id)
                s.step()
                s.reset()
            }
        }
        execSQL("COMMIT")
    }

    private fun SQLiteConnection.hasTriggerColumns(): Boolean {
        val columns = prepare("SELECT name FROM pragma_table_info('scheduled_tasks')").use { s ->
            buildSet { while (s.step()) add(s.getText(0)) }
        }
        return "triggerJson" in columns && "triggerStateJson" in columns
    }
}
