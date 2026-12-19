package dev.locus.core.database

import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals

/**
 * The v25 → v26 migration (quiet runs, docs/design/scheduled-runs.md, "Notify"): `scheduled_tasks.notifyMode` and
 * `lastNoNews`, run the way Room runs it ([QuietRunsMigration]'s statements).
 */
class QuietRunsMigrationTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: Sqlite3

    @Before
    fun setUp() {
        Sqlite3.assumeAvailable()
        db = Sqlite3(tmp.newFile("locus.db"))
        db.run(ExportedSchema(25).createAll())
    }

    private fun shape(table: String) =
        "SELECT name, type, \"notnull\", CASE WHEN dflt_value = 'NULL' THEN NULL ELSE dflt_value END, pk FROM pragma_table_info('$table');"
    private fun indices(table: String) = "SELECT name, sql FROM sqlite_master WHERE type = 'index' AND tbl_name = '$table' AND name NOT LIKE 'sqlite_%' ORDER BY name;"
    private fun foreignKeys(table: String) = "SELECT \"table\", \"from\", \"to\", on_delete FROM pragma_foreign_key_list('$table');"

    private fun task(id: String, title: String) =
        "INSERT INTO scheduled_tasks (id, title, prompt, intervalMinutes, enabled, createdAt, lastRunAt, lastConversationId, lastSummary) " +
            "VALUES ('$id', ${Sqlite3.literal(title)}, 'Check', 60, 1, 1, 5, 'c', 'Two new mails.');"

    @Test
    fun `the schema matches a fresh v26 database and keeps every row`() {
        db.run(task("t", "Inbox") + task("u", "Weather"))
        val before = db.run("SELECT * FROM scheduled_tasks ORDER BY id;")
        db.run(MIGRATE_25_26)
        val fresh = Sqlite3(tmp.newFile("fresh.db")).apply { run(ExportedSchema(26).createAll()) }
        val tables = "SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name;"
        assertEquals(fresh.rows(tables), db.rows(tables))
        for (table in fresh.rows(tables)) {
            assertEquals(fresh.run(shape(table)), db.run(shape(table)), table)
            assertEquals(fresh.run(indices(table)), db.run(indices(table)), table)
            assertEquals(fresh.run(foreignKeys(table)), db.run(foreignKeys(table)), table)
        }
        // The new columns come last: what was there is unchanged, and each task notifies always with no "no news" result.
        val after = db.run("SELECT * FROM scheduled_tasks ORDER BY id;").lines()
        assertEquals(before.lines().map { "$it|ALWAYS|0" }, after)
        assertEquals("ok", db.run("PRAGMA integrity_check;"))
    }

    @Test
    fun `an existing task gets Always and no quiet result`() {
        db.run(task("t", "Inbox"))
        db.run(MIGRATE_25_26)
        assertEquals(listOf("t|ALWAYS|0"), db.rows("SELECT id, notifyMode, lastNoNews FROM scheduled_tasks;"))
    }

    companion object {
        val MIGRATE_25_26 = QuietRunsMigration.STATEMENTS.joinToString(";\n", postfix = ";")
    }
}
