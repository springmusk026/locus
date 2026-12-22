package dev.locus.core.database

import androidx.room3.RoomOpenDelegate
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.lang.reflect.Proxy
import kotlin.test.assertEquals

/**
 * A phone on v19 or v22 updating straight to the current version, through the code Room itself runs: the generated
 * `LocusDatabase_AutoMigration_*_Impl` classes (from [LocusDatabase_Impl.createAutoMigrations]), the manual
 * migrations registered in [DatabaseModule], and the generated `onPostMigrate` that recreates the FTS sync triggers.
 * They run against [RecordingConnection], then the recorded SQL runs on a real database with a few rows in it, which
 * must end up shaped like a fresh database of the current version with every row kept.
 */
class ChainedMigrationTest {
    @get:Rule val tmp = TemporaryFolder()

    private val database = LocusDatabase_Impl()

    /** The generated open delegate: the current version, and the trigger SQL Room runs once migrations are done. */
    private val delegate = LocusDatabase_Impl::class.java.getDeclaredMethod("createOpenDelegate")
        .apply { isAccessible = true }.invoke(database) as RoomOpenDelegate

    private val current = delegate.version

    /** Room's auto-migrations, then the manual ones [DatabaseModule] registers. */
    private val migrations: List<Migration> = database.createAutoMigrations(emptyMap()) + MANUAL_MIGRATIONS

    /** The migrations a phone on [from] takes, one version at a time, as Room's migration path finds them. */
    private fun path(from: Int): List<Migration> = (from until current).map { v ->
        migrations.singleOrNull { it.startVersion == v } ?: error("No migration from v$v (current is v$current)")
    }

    @Test
    fun `every version from 19 to the current one has exactly one migration to the next`() {
        val steps = path(19).map { it.startVersion to it.endVersion }
        assertEquals((19 until current).map { it to it + 1 }, steps)
    }

    @Test
    fun `from v19 every row is kept and every table matches a fresh database`() {
        Sqlite3.assumeAvailable()
        migrateAndCompare(19, V19_ROWS)
    }

    @Test
    fun `from v22 every row is kept and every table matches a fresh database`() {
        Sqlite3.assumeAvailable()
        migrateAndCompare(22, V19_ROWS + V22_ROWS)
    }

    private fun migrateAndCompare(from: Int, rows: String) {
        val db = Sqlite3(tmp.newFile("v$from.db")).apply {
            run(ExportedSchema(from).createAll())
            run(rows)
        }
        val columns = db.rows(TABLES).filterNot { "_fts" in it }.associateWith { db.rows("SELECT name FROM pragma_table_info('$it');") }
        val before = contents(db, columns)
        val recorded = RecordingConnection()
        runBlocking {
            path(from).forEach { it.migrate(recorded) }
            delegate.onPostMigrate(recorded)
        }
        // Room's onPreMigrate drops the FTS sync triggers first; it finds them by reading sqlite_master, which the
        // recording connection can't answer, so it's done here.
        db.rows("SELECT name FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'room_fts_content_sync_%';")
            .forEach { db.run("DROP TRIGGER `$it`;") }
        // The only queries recorded are Room's `PRAGMA foreign_key_check` after a table rebuild: no output, no violation.
        assertEquals("", db.run(recorded.statements.joinToString(";\n", postfix = ";")), "foreign key violations")

        val fresh = Sqlite3(tmp.newFile("fresh$from.db")).apply { run(ExportedSchema(current).createAll()) }
        assertEquals(fresh.rows(OBJECTS), db.rows(OBJECTS))
        for (table in fresh.rows(TABLES)) assertEquals(fresh.rows(shape(table)), db.rows(shape(table)), table)
        assertEquals(before, contents(db, columns))
        // Search finds the rows from before the update, and each index holds what its table holds.
        assertEquals("1", db.run("SELECT COUNT(*) FROM message_fts WHERE message_fts MATCH 'adiós';"))
        assertEquals("1", db.run("SELECT COUNT(*) FROM audit_fts WHERE audit_fts MATCH 'listing';"))
        for (fts in listOf("message_fts", "audit_fts")) db.run("INSERT INTO $fts($fts, rank) VALUES ('integrity-check', 1);")
        assertEquals(emptyList(), db.rows("PRAGMA foreign_key_check;"))
    }

    /** Each table's rows in the [columns] it had before the update. */
    private fun contents(db: Sqlite3, columns: Map<String, List<String>>): Map<String, List<String>> =
        columns.mapValues { (table, names) -> db.rows("SELECT ${names.joinToString { "quote(`$it`)" }} FROM `$table`;").sorted() }

    /** Records each statement and answers it with no rows, so the migrations run without a database. */
    private class RecordingConnection : SQLiteConnection {
        val statements = mutableListOf<String>()

        override fun prepare(sql: String): SQLiteStatement {
            statements += sql
            return NO_ROWS
        }

        override fun close() = Unit
    }

    private companion object {
        /** A statement with no rows. Reading or binding a value fails, since the recorded SQL couldn't replay it. */
        val NO_ROWS = Proxy.newProxyInstance(SQLiteStatement::class.java.classLoader, arrayOf(SQLiteStatement::class.java)) { _, method, _ ->
            when (method.name) {
                "step" -> false
                "getColumnCount" -> 0
                "close", "reset", "clearBindings" -> null
                else -> throw UnsupportedOperationException("The recording connection can't answer ${method.name}")
            }
        } as SQLiteStatement

        const val TABLES = "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name;"

        /** Every table, index and trigger by name; the SQL of triggers and FTS tables, which Room creates verbatim. */
        const val OBJECTS = "SELECT type, name, tbl_name, CASE WHEN type = 'trigger' OR sql LIKE 'CREATE VIRTUAL%' THEN sql END " +
            "FROM sqlite_master WHERE name NOT LIKE 'sqlite_autoindex_%' ORDER BY type, name;"

        /**
         * Columns (by name: ALTER TABLE adds them at the end, and Room doesn't compare order), indices with their
         * columns and direction, and foreign keys. A nullable column's default of NULL counts as no default, as in Room's check.
         */
        fun shape(table: String) = "SELECT name, type, \"notnull\", pk, CASE WHEN \"notnull\" = 0 AND dflt_value = 'NULL' THEN NULL " +
            "ELSE dflt_value END FROM pragma_table_info('$table') ORDER BY name; " +
            "SELECT il.name, il.\"unique\", il.partial, (SELECT group_concat(ii.name || ' ' || ii.\"desc\", ',') FROM pragma_index_xinfo(il.name) AS ii WHERE ii.key) " +
            "FROM pragma_index_list('$table') AS il WHERE il.name NOT LIKE 'sqlite_autoindex_%' ORDER BY il.name; " +
            "SELECT \"table\", \"from\", \"to\", on_update, on_delete FROM pragma_foreign_key_list('$table') ORDER BY \"table\", \"from\";"

        /** Rows in the tables v19 has, each pointing at the others where it can. */
        const val V19_ROWS = "INSERT INTO projects (id, name, folder, memoryScope, createdAt, updatedAt) VALUES ('p', 'Notes', '/notes', 'PROJECT', 1, 1);" +
            "INSERT INTO conversations (id, title, providerId, systemPrompt, createdAt, updatedAt, projectId) " +
            "VALUES ('c', 'Scheduled: Inbox · 1 May', 'prov', 'prompt', 1, 2, 'p');" +
            "INSERT INTO conversations (id, title, providerId, systemPrompt, createdAt, updatedAt) VALUES ('d', 'Mine', 'prov', '', 1, 2);" +
            "INSERT INTO messages (id, conversationId, role, partsJson, createdAt, searchText) VALUES ('m1', 'c', 'USER', '[]', 3, 'hola');" +
            "INSERT INTO messages (id, conversationId, role, partsJson, createdAt, searchText) VALUES ('m2', 'c', 'ASSISTANT', '[]', 4, 'adiós');" +
            "INSERT INTO audit_log (id, conversationId, callId, toolName, argumentsJson, decision, resultPreview, isError, startedAt, finishedAt) " +
            "VALUES ('a2', 'c', 'k2', 'shell', '{}', 'AUTO_ALLOWED', 'a listing', 0, 20, 21), ('a1', 'c', 'k1', 'read_file', '{}', 'AUTO_ALLOWED', 'ok', 0, 10, 11);" +
            "INSERT INTO scheduled_tasks (id, title, prompt, intervalMinutes, enabled, createdAt, lastRunAt) VALUES ('t', 'Inbox', 'Check', 60, 1, 5, 6);" +
            "INSERT INTO task_runs (id, conversationId, startedAt, endedAt, outcome) VALUES ('r', 'c', 6, 7, 'done');" +
            "INSERT INTO usage_events (conversationId, source, createdAt) VALUES ('c', 'chat', 8);" +
            "INSERT INTO trigger_events (id, taskId, source, receivedAt, title, payload, decision) VALUES ('e', 't', 'sms', 9, 'Hi', '{}', 'RAN');"

        /** Rows in the tables v20 to v22 added. */
        const val V22_ROWS = "INSERT INTO proposals (id, conversationId, source, callId, toolName, argumentsJson, summary, flags, taintSources, " +
            "createdAt, expiresAt, status) VALUES ('x', 'c', 'chat', 'k3', 'send_sms', '{}', 'Send', '', '', 1, 2, 'PENDING');" +
            "INSERT INTO external_agent_chats VALUES ('d', 'claude-acp', NULL, '/workspace', NULL, '{}', 1, 2);"
    }
}
