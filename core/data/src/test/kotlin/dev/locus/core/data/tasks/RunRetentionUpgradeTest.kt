package dev.locus.core.data.tasks

import android.app.Application
import android.content.Context
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.database.AuditDao
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.MessageDao
import dev.locus.core.database.ScheduledTaskDao
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An update from every database version since the first, then the first clean-up of run chats (#856): the database is made
 * from the schema that version exported, opened by the app's own Room (its real migrations, on a real SQLite; see
 * RestoredRoomOpenTest for the reflection), and pruned through the real DAOs. Only the runs' own old chats go.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class RunRetentionUpgradeTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val locale = Locale.getDefault()
    private var database: Any? = null

    @After
    fun close() {
        closeDatabase()
        Locale.setDefault(locale)
    }

    private fun closeDatabase() {
        database?.let { it.javaClass.getMethod("close").invoke(it) }
        database = null
    }

    private class Schema(val version: Int) {
        private val entities = Json.parseToJsonElement(File("$DIR/$version.json").readText()).jsonObject.getValue("database").jsonObject
            .also { setup = it.getValue("setupQueries").jsonArray.map { q -> q.jsonPrimitive.content } }
            .getValue("entities").jsonArray.map { it.jsonObject }
        private lateinit var setup: List<String>

        private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

        fun has(table: String) = entities.any { it.text("tableName") == table }

        fun create(db: SQLiteConnection) {
            entities.forEach { e ->
                val sql = listOf(e.text("createSql")) + (e["indices"] as? JsonArray).orEmpty().map { it.jsonObject.text("createSql") } +
                    (e["contentSyncTriggers"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
                sql.forEach { db.execSQL(it.replace("\${TABLE_NAME}", e.text("tableName"))) }
            }
            setup.forEach(db::execSQL)
            db.execSQL("PRAGMA user_version = $version")
        }

        /** Inserts those of [values] this version has a column for, its other required columns empty. */
        fun insert(db: SQLiteConnection, table: String, values: Map<String, Any?>) {
            val fields = entities.first { it.text("tableName") == table }.getValue("fields").jsonArray.map { it.jsonObject }
            val row = fields.mapNotNull { f ->
                val name = f.text("columnName")
                val required = f["notNull"]?.jsonPrimitive?.content == "true" && f["defaultValue"] == null
                when {
                    name in values -> name to values[name]
                    required && name != "seq" -> name to (if (f.text("affinity") == "TEXT") "" else 0L)
                    else -> null
                }
            }
            db.prepare("INSERT INTO `$table` (${row.joinToString { "`${it.first}`" }}) VALUES (${row.joinToString { "?" }})").use { s ->
                row.forEachIndexed { i, (_, v) -> if (v == null) s.bindNull(i + 1) else if (v is String) s.bindText(i + 1, v) else s.bindLong(i + 1, (v as Number).toLong()) }
                s.step()
            }
        }
    }

    /** What the clean-up after the update must leave alone, by chat id, and what it deletes ([OLD]). */
    private fun titles(date: String) = linkedMapOf(
        "old-1" to "Scheduled: Inbox · $date", "old-2" to "Event: Inbox · $date",
        "ending" to "Scheduled: Inbox · notes to keep", "between" to "Scheduled: Inbox · notes · $date", "after" to "Scheduled: Inbox · $date, important",
        "number" to "Event: Inbox · $date (2)", "fork" to "Scheduled: Inbox · $date (fork)", "renamed" to "Weekly notes",
        "pinned" to "Scheduled: Inbox · $date", "replied" to "Scheduled: Inbox · $date", "gone-task" to "Scheduled: Mail · $date",
        "newest" to "Scheduled: Inbox · $date",
    )

    private fun oldDatabase(version: Int, date: String): File {
        val file = context.getDatabasePath("locus.db")
        file.parentFile?.mkdirs()
        listOf("", "-wal", "-shm", "-journal").forEach { File(file.path + it).delete() }
        val db = BundledSQLiteDriver().open(file.path)
        try {
            val schema = Schema(version)
            schema.create(db)
            if (schema.has("scheduled_tasks")) {
                schema.insert(db, "scheduled_tasks", mapOf("id" to "t", "title" to "Inbox", "prompt" to "Check", "intervalMinutes" to 60, "enabled" to 1, "createdAt" to 1))
            }
            titles(date).entries.forEachIndexed { i, (id, title) ->
                // From 25 on: as that upgrade left them, linked by how the title starts.
                val linked = title.startsWith("Scheduled: Inbox · ") || title.startsWith("Event: Inbox · ")
                val link = "t".takeIf { linked && id != "pinned" && id != "fork" }
                schema.insert(
                    db, "conversations",
                    mapOf("id" to id, "title" to title, "createdAt" to i + 1, "updatedAt" to i + 1, "pinned" to (if (id == "pinned") 1 else 0), "runOfTaskId" to link),
                )
                for (n in 1..if (id == "replied") 2 else 1) {
                    schema.insert(
                        db, "messages",
                        mapOf("id" to "$id-$n", "conversationId" to id, "role" to "USER", "partsJson" to """[{"kind":"text","text":"Check"}]""", "createdAt" to n, "searchText" to "Check"),
                    )
                }
            }
        } finally {
            db.close()
        }
        return file
    }

    private inline fun <reified T> dao(name: String): T = database!!.let { it.javaClass.getMethod(name).invoke(it) } as T

    /** Updates a phone on [version] and cleans up, keeping one run; returns the chats left. */
    private suspend fun left(g: TestGraph, version: Int, date: String): Set<String> {
        oldDatabase(version, date)
        val module = Class.forName("dev.locus.core.database.DatabaseModule")
        database = module.getMethod("database", Context::class.java).invoke(module.getField("INSTANCE").get(null), context)
        val chats = dao<ConversationDao>("conversationDao")
        val tasks = dao<ScheduledTaskDao>("scheduledTaskDao")
        tasks.setKeepRuns("t", 1)
        val repository = ConversationRepository(chats, dao<MessageDao>("messageDao"), dao<AuditDao>("auditDao"), g.settingsRepository, g.home)
        val retention = RunRetention(
            chats, tasks, g.settingsRepository, g.runner, ChatDeleter(repository, g.runner, browser = null, drafts = null, external = null, appLock = null),
            notices = null, drafts = null, scope = g.scope,
        )
        retention.pruneAll()
        // Again, as the next start does: nothing more goes.
        assertEquals(0, retention.pruneAll(), "v$version")
        return chats.existingIds(titles(date).keys.toList()).toSet().also { closeDatabase() }
    }

    @Test
    fun `from every version, only the runs' own old chats go`() = runTest {
        Locale.setDefault(Locale.US)
        val g = TestGraph(backgroundScope)
        val all = titles("").keys
        val newest = File(DIR).list().orEmpty().maxOf { it.removeSuffix(".json").toInt() }
        assertTrue(newest >= 28)
        // No tasks yet in v1: nothing to clean up.
        assertEquals(all, left(g, 1, "1/5/26, 9:00 AM"))
        // v2 couldn't pin a chat yet: that one is an ordinary old run.
        assertEquals(all - OLD - "pinned", left(g, 2, "1/5/26, 9:00 AM"), "v2")
        for (version in 3..newest) assertEquals(all - OLD, left(g, version, "1/5/26, 9:00 AM"), "v$version")
    }

    @Test
    fun `in each of Locus's languages and with both clocks`() = runTest {
        val g = TestGraph(backgroundScope)
        val dates = listOf(
            "en-US" to "1/5/26, 21:00", "es-ES" to "5/1/26, 9:00", "es-ES" to "5/1/26, 9:00 a.\u00A0m.", "pt-BR" to "05/01/2026, 09:00",
            "pt-BR" to "05/01/2026, 9:00 PM", "zh-CN" to "2026/1/5 09:00", "zh-CN" to "2026/1/5 上午9:00", "de-DE" to "05.01.26, 09:00",
        )
        for ((language, date) in dates) {
            Locale.setDefault(Locale.forLanguageTag(language))
            // The last version without the link, and the first with it.
            for (version in 24..25) assertEquals(titles("").keys - OLD, left(g, version, date), "$language $date v$version")
        }
        // The phone's language changed since the runs: unsure, so all stay.
        Locale.setDefault(Locale.forLanguageTag("pt-BR"))
        assertEquals(titles("").keys, left(g, 24, "2026/1/5 上午9:00"))
    }

    private companion object {
        const val DIR = "../database/schemas/dev.locus.core.database.LocusDatabase"

        /** The runs' own chats past the newest one. */
        val OLD = setOf("old-1", "old-2")
    }
}
