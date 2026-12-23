package dev.locus.core.data.backup

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READWRITE
import androidx.sqlite.execSQL
import java.io.File

/**
 * The database snapshot of a backup without keys, cleaned (#847, docs/design/backup.md, "Chats without keys"). It runs
 * on the snapshot `VACUUM INTO` made, on a connection of its own, never on the live database: every TEXT column by its
 * rule ([SnapshotColumns]), then once more over each chat that drafted a connector, with what that connector's cleaning
 * removed. Then the triggers are put back, the changed search indexes rebuilt, and the result `VACUUM INTO` a second
 * file, so no freed page or index segment keeps a deleted word; the first is deleted. A snapshot nothing changes in is
 * used as it is. The scratch file's durability doesn't matter (`synchronous = OFF`, the journal in memory, a
 * transaction per batch); any failure fails the backup, which never falls back to the uncleaned copy.
 */
internal class SnapshotCleaner(
    private val vault: Collection<String>,
    /** Called between batches: throws to stop (a cancelled backup). */
    private val check: () -> Unit = {},
    private val driver: BundledSQLiteDriver = BundledSQLiteDriver(),
) {
    /** The file to back up, how many rows changed, and how long cleaning, rebuilding and the second vacuum took. */
    class Result(val file: File, val rows: Int, val cleanMs: Long, val rebuildMs: Long, val vacuumMs: Long)

    fun clean(snapshot: File): Result {
        val cleaned = File(snapshot.parentFile, "$CLEANED_PREFIX${snapshot.name}")
        cleaned.delete()
        val start = System.nanoTime()
        val connection = driver.open(snapshot.path, SQLITE_OPEN_READWRITE)
        var timing = longArrayOf(0, 0, 0)
        val rows = try {
            connection.execSQL("PRAGMA synchronous = OFF")
            connection.prepare("PRAGMA journal_mode = MEMORY").use { it.step() }
            val db = SnapshotDb(connection, check)
            val chats = ChatChanges()
            SnapshotPass(db, BackupText(vault), chats).all()
            chats.removed.toList().forEach { (chat, extra) -> SnapshotPass(db, BackupText(vault, extra), chats).chat(chat) }
            timing[0] = elapsed(start)
            if (db.rows > 0) {
                db.finish()
                timing[1] = elapsed(start) - timing[0]
                connection.prepare("VACUUM INTO ?").use { it.bindText(1, cleaned.absolutePath); it.step() }
                timing[2] = elapsed(start) - timing[0] - timing[1]
            }
            db.rows
        } finally {
            connection.close()
            File(snapshot.path + "-journal").delete()
        }
        if (rows == 0) return Result(snapshot, 0, timing[0], 0, 0)
        check(snapshot.delete()) { "Could not delete the uncleaned snapshot" }
        return Result(cleaned, rows, timing[0], timing[1], timing[2])
    }

    private fun elapsed(start: Long) = (System.nanoTime() - start) / NANOS_PER_MS

    private companion object {
        const val CLEANED_PREFIX = "cleaned-"
        const val NANOS_PER_MS = 1_000_000L
    }
}
