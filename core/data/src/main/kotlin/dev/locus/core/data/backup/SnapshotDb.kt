package dev.locus.core.data.backup

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * The database snapshot of a backup without keys, open for [SnapshotCleaner]: its rows read in rowid order, [BATCH] at
 * a time, so memory doesn't grow with the history, and only the columns that changed written back, a transaction per
 * batch. Nothing else ever opens this file, so before the first write its triggers are dropped (Room's search index
 * triggers would rewrite the index for every row) and [finish] puts them back exactly as they were, then rebuilds each
 * search index whose text changed.
 */
internal class SnapshotDb(private val connection: SQLiteConnection, private val check: () -> Unit) {
    /** The triggers dropped before the first write, as `sqlite_master` holds them; null until then. */
    private var triggers: List<String>? = null
    private var open = false
    private val changed = mutableMapOf<String, MutableSet<String>>()

    /** How many rows were written. */
    var rows = 0
        private set

    fun has(table: String): Boolean =
        connection.prepare("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?").use { it.bindText(1, table); it.step(); it.getLong(0) > 0 }

    /**
     * Each row of [table] (in rowid order, where [filter]'s column holds its value) with [columns]' values, to [visit].
     * [visit] may [update] the row it gets.
     */
    fun rows(table: String, columns: List<String>, filter: Pair<String, String>? = null, visit: (Long, List<String?>) -> Unit) {
        val where = filter?.let { " AND `${it.first}` = ?" }.orEmpty()
        val sql = "SELECT rowid, ${columns.joinToString { "`$it`" }} FROM `$table` WHERE rowid > ?$where ORDER BY rowid LIMIT $BATCH"
        var after = Long.MIN_VALUE
        while (true) {
            check()
            val batch = connection.prepare(sql).use { s ->
                s.bindLong(1, after)
                filter?.let { s.bindText(2, it.second) }
                buildList { while (s.step()) add(s.getLong(0) to columns.indices.map { i -> if (s.isNull(i + 1)) null else s.getText(i + 1) }) }
            }
            if (batch.isEmpty()) break
            batch.forEach { (rowid, values) -> visit(rowid, values) }
            after = batch.last().first
            if (open) connection.execSQL("COMMIT").also { open = false }
        }
    }

    /** Writes [values] (column to its new text, or null) into [table]'s row [rowid]. */
    fun update(table: String, rowid: Long, values: Map<String, String?>) {
        if (triggers == null) triggers = dropTriggers()
        if (!open) connection.execSQL("BEGIN").also { open = true }
        val sql = "UPDATE `$table` SET ${values.keys.joinToString { "`$it` = ?" }} WHERE rowid = ?"
        connection.prepare(sql).use { s ->
            values.values.forEachIndexed { i, v -> if (v == null) s.bindNull(i + 1) else s.bindText(i + 1, v) }
            s.bindLong(values.size + 1, rowid)
            s.step()
        }
        changed.getOrPut(table) { mutableSetOf() } += values.keys
        rows++
    }

    private fun dropTriggers(): List<String> {
        val found = connection.prepare("SELECT name, sql FROM sqlite_master WHERE type = 'trigger' ORDER BY rowid").use { s ->
            buildList { while (s.step()) add(s.getText(0) to s.getText(1)) }
        }
        found.forEach { (name, _) -> connection.execSQL("DROP TRIGGER `$name`") }
        return found.map { it.second }
    }

    /**
     * Puts the triggers back and rebuilds each search index whose table had an indexed column changed (`rebuild` reads
     * the index's whole table again, so no deleted word stays in its segments).
     */
    fun finish() {
        connection.execSQL("BEGIN")
        SnapshotColumns.INDEXES.forEach { (table, index) ->
            val indexed = SnapshotColumns.TABLES[index].orEmpty().keys
            if (changed[table].orEmpty().any { it in indexed }) connection.execSQL("INSERT INTO `$index`(`$index`) VALUES('rebuild')")
        }
        triggers.orEmpty().forEach(connection::execSQL)
        connection.execSQL("COMMIT")
    }

    private companion object {
        /** Rows read at a time: few enough that a batch of long tool results stays small. */
        const val BATCH = 32
    }
}
