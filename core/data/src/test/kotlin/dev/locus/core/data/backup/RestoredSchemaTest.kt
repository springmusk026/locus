package dev.locus.core.data.backup

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [RestoredSchema] on databases of every version Locus restores, and on ones with something else in them. */
class RestoredSchemaTest {
    @get:Rule val tmp = TemporaryFolder()

    private val driver = BundledSQLiteDriver()
    private val schema = RestoredSchema(driver)
    private val versions = File("../database/schemas/dev.locus.core.database.LocusDatabase").listFiles { f -> f.extension == "json" }.orEmpty()
        .sortedBy { it.nameWithoutExtension.toInt() }

    /** What Room runs to make the database in the exported schema [file]. */
    private fun statements(file: File): List<String> {
        val database = Json.parseToJsonElement(file.readText()).jsonObject.getValue("database").jsonObject
        return database.getValue("entities").jsonArray.map { it.jsonObject }.flatMap { e ->
            val table = e.getValue("tableName").jsonPrimitive.content
            fun all(key: String, sql: (JsonObject) -> String) = (e[key] as? JsonArray).orEmpty().map { sql(it.jsonObject) }
            val triggers = (e["contentSyncTriggers"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
            (listOf(e.getValue("createSql").jsonPrimitive.content) + all("indices") { it.getValue("createSql").jsonPrimitive.content } + triggers)
                .map { it.replace("\${TABLE_NAME}", table) }
        } + database.getValue("setupQueries").jsonArray.map { it.jsonPrimitive.content }
    }

    private fun database(statements: List<String>): File = File(tmp.newFolder(), "locus.db").also { file -> file.sql { statements.forEach(::execSQL) } }

    private fun <T> File.sql(block: SQLiteConnection.() -> T): T {
        val c = driver.open(path)
        try {
            return c.block()
        } finally {
            c.close()
        }
    }

    private fun File.triggers(): Map<String, String> = sql {
        prepare("SELECT name, sql FROM sqlite_master WHERE type = 'trigger'").use { s -> buildMap { while (s.step()) put(s.getText(0), s.getText(1)) } }
    }

    private val current get() = statements(versions.last())

    @Test
    fun `a database of any version passes and stays as it is`() {
        assertTrue(versions.size >= 28)
        versions.forEach { version ->
            val file = database(statements(version))
            val before = file.readBytes()
            assertEquals(emptyList(), schema.prepare(file), version.name)
            assertContentEquals(before, file.readBytes(), version.name)
        }
        val made = versions.flatMap { v -> database(statements(v)).triggers().entries.map { it.key to it.value } }.toSet()
        assertEquals(RestoredSchema.SEARCH_TRIGGERS.values.flatten().toSet(), made.map { it.second }.toSet())
    }

    /** SQLite writes a renamed table's name with other quotes, and puts an added column's text into the table's. */
    @Test
    fun `a database whose tables were rebuilt and widened by updates passes`() {
        val file = database(current)
        file.sql {
            prepare("SELECT sql FROM sqlite_master WHERE name = 'task_runs'").use { it.step(); it.getText(0) }
                .replace("`task_runs`", "`_new_task_runs`").let(::execSQL)
            execSQL("DROP TABLE task_runs")
            execSQL("ALTER TABLE `_new_task_runs` RENAME TO `task_runs`")
            execSQL("ALTER TABLE `projects` ADD COLUMN `later` TEXT NOT NULL DEFAULT 'ALWAYS'")
        }
        assertEquals(emptyList(), schema.prepare(file))
    }

    @Test
    fun `whatever triggers a database has, it ends with Locus's own`() {
        val file = database(current)
        val own = file.triggers()
        file.sql {
            execSQL("CREATE TRIGGER `odd``name` AFTER DELETE ON reach_me_outbox BEGIN UPDATE scheduled_tasks SET enabled = 1; END")
            execSQL("DROP TRIGGER room_fts_content_sync_audit_fts_AFTER_INSERT")
            execSQL("DROP TRIGGER room_fts_content_sync_message_fts_BEFORE_DELETE")
            execSQL("CREATE TRIGGER room_fts_content_sync_message_fts_BEFORE_DELETE BEFORE DELETE ON messages BEGIN UPDATE scheduled_tasks SET enabled = 1; END")
        }
        assertEquals(emptyList(), schema.prepare(file))
        assertEquals(own, file.triggers())
        assertEquals(listOf("locus.db"), file.parentFile!!.list()!!.toList(), "nothing is left beside it")
    }

    @Test
    fun `a database with anything but Locus's tables, search indexes and plain indexes is refused`() {
        listOf(
            "CREATE VIEW more AS SELECT 1",
            "CREATE TABLE more (a)",
            "CREATE TABLE `_new_scheduled_tasks` (`id` TEXT NOT NULL, `enabled` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            "CREATE INDEX some ON scheduled_tasks (enabled) WHERE enabled = 1",
            "CREATE INDEX `some` ON `scheduled_tasks` (abs(`enabled`))",
            "CREATE INDEX `some` ON `scheduled_tasks` (`enabled` DESC)",
            "CREATE UNIQUE INDEX `some` ON `scheduled_tasks` (`enabled`)",
        ).forEach { sql ->
            val file = database(current + sql)
            assertEquals(1, schema.prepare(file).size, sql)
        }
        assertTrue("table more isn't as Locus makes it" in schema.prepare(database(current + "CREATE VIRTUAL TABLE more USING fts5(a)")))
    }

    @Test
    fun `a table that isn't as Locus makes it is refused`() {
        val enabled = "`enabled` INTEGER NOT NULL"
        assertTrue(current.any { "`scheduled_tasks`" in it && enabled in it })
        listOf(
            "`enabled` INTEGER NOT NULL GENERATED ALWAYS AS (1) STORED",
            "`enabled` INTEGER AS (1)",
            "`enabled` INTEGER NOT NULL DEFAULT (abs(1))",
            "`enabled` INTEGER NOT NULL CHECK (`enabled` = 1)",
            "`enabled` INTEGER NOT NULL ON CONFLICT IGNORE",
            "`enabled` INTEGER NOT NULL COLLATE NOCASE",
            "`enabled` INTEGER NOT NULL UNIQUE",
            "`enabled` INTEGER NOT NULL REFERENCES `conversations`(`pinned`) ON UPDATE CASCADE",
            "`enabled` INTEGER NOT NULL /* 1 */",
        ).forEach { column ->
            val file = database(current.map { if ("TABLE IF NOT EXISTS `scheduled_tasks`" in it) it.replace(enabled, column) else it })
            assertEquals(listOf("table scheduled_tasks isn't as Locus makes it"), schema.prepare(file), column)
        }
        val renamed = database(current.map { it.replace("`reach_me_outbox`", "`REACH_ME_OUTBOX`") })
        assertTrue(schema.prepare(renamed).any { "REACH_ME_OUTBOX" in it })
        val search = database(current.filterNot { "message_fts" in it } + "CREATE VIRTUAL TABLE message_fts USING fts5(searchText)")
        assertTrue("table message_fts isn't as Locus makes it" in schema.prepare(search))
        val view = database(current.filterNot { "`reach_me_outbox`" in it } + "CREATE VIEW reach_me_outbox AS SELECT id FROM scheduled_tasks")
        assertEquals(listOf("view reach_me_outbox isn't as Locus makes it"), schema.prepare(view))
    }

    @Test
    fun `a file that isn't a database is refused`() {
        val file = File(tmp.newFolder(), "locus.db").apply { writeText("not a database, but long enough to look at") }
        assertEquals(1, schema.prepare(file).size)
        assertEquals(1, schema.prepare(File(tmp.root, "absent.db")).size)
    }
}
