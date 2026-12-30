package dev.locus.core.data.backup

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READWRITE
import androidx.sqlite.execSQL
import java.io.File

/**
 * A restored database holds what Room makes for Locus and nothing else (docs/design/backup.md, "Restore"): Locus's
 * tables with plain columns, indexes on whole columns, the two search indexes and the triggers that keep those in step. It
 * runs on the staged copy before anything else reads or writes it. What Room makes is the same in every version Locus
 * restores: `RestoredSchemaTest` goes through all the exported schemas, so a new table or trigger has to be added here.
 */
class RestoredSchema(private val driver: BundledSQLiteDriver = BundledSQLiteDriver()) {
    /**
     * What [file] holds that isn't Locus's, for refusing the backup; empty when there is nothing, and then its triggers
     * are Locus's own, with Locus's own SQL.
     */
    fun prepare(file: File): List<String> {
        val connection = try {
            driver.open(file.path, SQLITE_OPEN_READWRITE)
        } catch (e: SQLiteException) {
            return listOf("Can't open the database: ${e.message}")
        }
        return try {
            connection.execSQL("PRAGMA trusted_schema = OFF")
            connection.problems().also { if (it.isEmpty()) connection.renewTriggers() }
        } catch (e: SQLiteException) {
            listOf("The database can't be read: ${e.message}")
        } finally {
            connection.close()
            // As in RestoredDatabaseCheck: nothing beside the staged database may be swapped in with it.
            listOf("-wal", "-shm", "-journal").forEach { File(file.path + it).delete() }
        }
    }

    /** One row of `sqlite_master`. */
    private class Item(val type: String, val name: String, val table: String, val sql: String?)

    private fun SQLiteConnection.items(): List<Item> =
        prepare("SELECT type, name, tbl_name, sql FROM sqlite_master ORDER BY rowid").use { s ->
            buildList { while (s.step()) add(Item(s.getText(0), s.getText(1), s.getText(2), if (s.isNull(SQL)) null else s.getText(SQL))) }
        }

    private fun SQLiteConnection.problems(): List<String> =
        items().filterNot { it.type == "trigger" || it.isOwn() }.map { "${it.type} ${it.name} isn't as Locus makes it" }

    private fun Item.isOwn(): Boolean = when {
        name in SYSTEM_TABLES -> type == "table" && sql == SYSTEM_TABLES[name]
        type == "table" -> name in TABLES && sql.names(TABLE) == listOf(name)
        // SQLite's own index behind a primary key has no SQL.
        type == "index" && sql == null -> name.startsWith("sqlite_autoindex_")
        type == "index" -> sql.names(INDEX) == listOf(name, table) || name in UNIQUE && sql.names(UNIQUE_INDEX) == listOf(name, table)
        else -> false
    }

    /** The names [form] picks out when the whole statement has that form, without their quotes. */
    private fun String?.names(form: Regex): List<String>? =
        this?.takeIf { it.length <= MAX_SQL }?.let(form::matchEntire)?.groupValues?.drop(1)?.map { it.drop(1).dropLast(1) }

    /** Leaves exactly [SEARCH_TRIGGERS] for the search indexes there are; writes nothing when they are there already. */
    private fun SQLiteConnection.renewTriggers() {
        val items = items()
        val indexes = items.map { it.name }.filter { it in SEARCH_TRIGGERS }
        val own = indexes.flatMap { SEARCH_TRIGGERS.getValue(it) }
        val found = items.filter { it.type == "trigger" }
        if (found.map { it.sql }.toSet() == own.toSet()) return
        execSQL("BEGIN IMMEDIATE")
        found.forEach { execSQL("DROP TRIGGER `${it.name.replace("`", "``")}`") }
        own.forEach(::execSQL)
        execSQL("COMMIT")
        check(items().filter { it.type == "trigger" }.map { it.sql }.toSet() == own.toSet()) { "The restored database's triggers aren't Locus's" }
    }

    internal companion object {
        /** Every table of every version (core/database's exported schemas). */
        val TABLES = setOf(
            "conversations", "messages", "audit_log", "scheduled_tasks", "usage_events", "file_changes", "task_runs", "projects", "trigger_events",
            "proposals", "external_agent_chats", "reach_me_outbox",
        )

        /** The indexes that keep something from being there twice. */
        val UNIQUE = setOf("index_messages_id", "index_audit_log_id", "index_file_changes_turnId_path")

        private fun syncTriggers(index: String, table: String, vararg columns: String): List<String> {
            val names = columns.joinToString("") { ", `$it`" }
            val values = columns.joinToString("") { ", NEW.`$it`" }
            val delete = "BEGIN DELETE FROM `$index` WHERE `rowid`=OLD.`seq`; END"
            val insert = "BEGIN INSERT INTO `$index`(`rowid`$names) VALUES (NEW.`seq`$values); END"
            return listOf("BEFORE UPDATE" to delete, "BEFORE DELETE" to delete, "AFTER UPDATE" to insert, "AFTER INSERT" to insert).map { (at, body) ->
                "CREATE TRIGGER room_fts_content_sync_${index}_${at.replace(' ', '_')} $at ON `$table` $body"
            }
        }

        /** Room's triggers for each search index, as `sqlite_master` keeps them. */
        val SEARCH_TRIGGERS = mapOf(
            "message_fts" to syncTriggers("message_fts", "messages", "searchText"),
            "audit_fts" to syncTriggers("audit_fts", "audit_log", "argumentsJson", "resultPreview"),
        )

        /** The search indexes with FTS5's own tables behind them, Room's and SQLite's bookkeeping: always this SQL. */
        private val SYSTEM_TABLES = buildMap {
            put("message_fts", "CREATE VIRTUAL TABLE `message_fts` USING FTS5(`searchText`, tokenize=`unicode61 remove_diacritics 2`, content=`messages`, content_rowid=`seq`)")
            put("audit_fts", "CREATE VIRTUAL TABLE `audit_fts` USING FTS5(`argumentsJson`, `resultPreview`, tokenize=`trigram`, content=`audit_log`, content_rowid=`seq`)")
            SEARCH_TRIGGERS.keys.forEach { index ->
                put("${index}_data", "CREATE TABLE '${index}_data'(id INTEGER PRIMARY KEY, block BLOB)")
                put("${index}_idx", "CREATE TABLE '${index}_idx'(segid, term, pgno, PRIMARY KEY(segid, term)) WITHOUT ROWID")
                put("${index}_docsize", "CREATE TABLE '${index}_docsize'(id INTEGER PRIMARY KEY, sz BLOB)")
                put("${index}_config", "CREATE TABLE '${index}_config'(k PRIMARY KEY, v) WITHOUT ROWID")
            }
            put("room_master_table", "CREATE TABLE room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            put("sqlite_sequence", "CREATE TABLE sqlite_sequence(name,seq)")
            put("sqlite_stat1", "CREATE TABLE sqlite_stat1(tbl,idx,stat)")
            put("sqlite_stat4", "CREATE TABLE sqlite_stat4(tbl,idx,neq,nlt,ndlt,sample)")
            put("android_metadata", "CREATE TABLE android_metadata (locale TEXT)")
        }

        /** The statement's place in what [items] asks for. */
        private const val SQL = 3

        /** Longer than any statement of Locus's, by far. */
        private const val MAX_SQL = 20_000

        private const val Q = "[`\"]"
        private const val NAME = "(?:`\\w+`|\"\\w+\")"

        /** A column with a type and, at most, a key, NOT NULL and a literal default: nothing is worked out from other columns. */
        private const val COLUMN = "$NAME (?:TEXT|INTEGER|REAL)(?: NOT NULL| PRIMARY KEY(?: AUTOINCREMENT)?| DEFAULT (?:NULL|\\d+|'[^']*'))*"

        /** The links between tables: a chat's rows go with the chat, a task's events with the task. */
        private const val LINK = "FOREIGN KEY\\((?:${Q}conversationId$Q\\) REFERENCES ${Q}conversations$Q|${Q}taskId$Q\\) REFERENCES ${Q}scheduled_tasks$Q)" +
            "\\(${Q}id$Q\\) ON UPDATE NO ACTION ON DELETE CASCADE"
        private const val COLUMNS = "\\($NAME(?:, ?$NAME)*\\)"
        private const val PART = "(?:$COLUMN|PRIMARY KEY$COLUMNS|$LINK)"

        private val TABLE = Regex("CREATE TABLE ($NAME) \\($PART(?:, $PART)* ?\\)")
        private val INDEX = Regex("CREATE INDEX ($NAME) ON ($NAME) $COLUMNS")
        private val UNIQUE_INDEX = Regex("CREATE UNIQUE INDEX ($NAME) ON ($NAME) $COLUMNS")
    }
}
