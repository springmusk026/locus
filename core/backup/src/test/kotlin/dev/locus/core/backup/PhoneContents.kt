package dev.locus.core.backup

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import androidx.sqlite.execSQL
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.restore.RestoreFiles
import dev.locus.core.datastore.DataStoreFiles
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Part
import dev.locus.core.testing.TestGraph
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.nio.file.Files
import java.util.Random

/** Everything a phone holds, by kind; two are equal only when all of it is. */
internal data class PhoneContents(
    /** Each table's rows as text. The restore's time in a trigger's state is left out. */
    val tables: Map<String, List<String>>,
    val settings: AppSettings,
    val vault: Map<String, String>,
    val agentHome: Map<String, String>,
    val workspace: Map<String, String>,
    /** What describes the workspace and database beside them: the SSH sync state, deletes waiting for Undo, checked run chats. */
    val beside: Map<String, String>,
    /** Tasks WorkManager has. */
    val scheduled: Set<String>,
) {
    /** Which kinds are as in [other]: for a message that says what was mixed. */
    fun sameAs(other: PhoneContents): List<String> = listOfNotNull(
        "tables".takeIf { tables == other.tables }, "settings".takeIf { settings == other.settings }, "vault".takeIf { vault == other.vault },
        "agent-home".takeIf { agentHome == other.agentHome }, "workspace".takeIf { workspace == other.workspace }, "beside".takeIf { beside == other.beside },
        "scheduled".takeIf { scheduled == other.scheduled },
    )
}

/** Every file and folder under [dir], with its content (hashed). */
internal fun filesOf(dir: File): Map<String, String> = dir.walkTopDown().filter { it != dir }.associate { f ->
    f.relativeTo(dir).invariantSeparatorsPath to if (f.isDirectory) "<folder>" else "${f.length()} bytes, ${f.readBytes().contentHashCode()}"
}

/** Every row of every table in [file], Room's own bookkeeping included. */
internal fun tablesOf(file: File): Map<String, List<String>> {
    val db = BundledSQLiteDriver().open(file.path, SQLITE_OPEN_READONLY)
    try {
        val tables = db.prepare("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name").use { s -> buildList { while (s.step()) add(s.getText(0)) } }
        return tables.associateWith { table ->
            db.prepare("SELECT * FROM `$table`").use { s ->
                buildList {
                    while (s.step()) {
                        add((0 until s.getColumnCount()).joinToString { c ->
                            val value = when {
                                s.isNull(c) -> "NULL"
                                s.getColumnType(c) == BLOB -> s.getBlob(c).contentHashCode().toString()
                                else -> s.getText(c)
                            }
                            "${s.getColumnName(c)}=" + if (s.getColumnName(c) == "triggerStateJson") value.replace(TIME, "<time>") else value
                        })
                    }
                }.sorted()
            }
        }
    } finally {
        db.close()
    }
}

private const val BLOB = 4

/** Seconds or milliseconds since 1970, as a restore writes them into a trigger's state. */
private val TIME = Regex("""\b1[6-9]\d{8}(\d{3})?\b""")

/** A phone in use by [who]: two rows in every table, every setting changed, saved keys and files, all naming [who]. */
internal class UsedPhone(private val who: String, private val pictureBytes: Int = 100_000) {
    /** The disk of such a phone, its process ended. */
    suspend fun disk(idle: TestGraph, owner: String = "this phone"): PhoneDisk {
        val root = Files.createTempDirectory("locus-phone").toFile()
        val disk = PhoneDisk(root)
        fillDatabase(File(root, "databases/locus.db").apply { parentFile!!.mkdirs() })
        val files = File(root, "files")
        write(File(files, "datastore/${DataStoreFiles.SETTINGS}"), everySetting().toString())
        fillHome(File(files, "agent-home"))
        fillWorkspace(File(files, "workspace"))
        write(File(files, "remote-sync/project.json"), "what $who last agreed with the machine")
        write(File(root, "no-backup/${RestoreFiles.STAGED_DELETES_FILE}"), "[]")
        write(File(root, "no-backup/${RestoreFiles.RUN_CHATS_CHECKED_FILE}"), "1")
        // Two processes: one that seals what was put there from outside, and one that finds it all as its own.
        val first = BackupPhone(disk, idle, owner = owner)
        first.sealAll()
        val sealed = first.end()
        first.close()
        disk.delete()
        val second = BackupPhone(sealed, idle, owner = owner)
        second.start()
        second.putInVault(mapOf("provider:main" to "$who-provider-key", "connector:weather" to "$who-weather-key", "ssh:box:password" to "$who-ssh"))
        second.scheduleTasks()
        check(second.sealAlerts.isEmpty()) { "The phone holds something back: ${second.sealAlerts}" }
        return second.end().also {
            second.close()
            sealed.delete()
        }
    }

    private fun write(file: File, text: String) {
        file.parentFile!!.mkdirs()
        file.writeText(text)
    }

    private fun fillHome(home: File) {
        write(File(home, "IDENTITY.md"), "I belong to $who.\n")
        write(File(home, "PROFILE.md"), "- $who likes Kotlin\n")
        write(File(home, "memory/MEMORY.md"), "- [Topic](topic.md) of $who\n")
        write(File(home, "memory/topic.md"), "What $who said, with ümlauts and 日本語.\n")
        write(File(home, "memory/$who 日本語.md"), "A name that isn't ASCII.\n")
        write(File(home, "skills/greet/SKILL.md"), "---\nname: greet\ndescription: Greets $who\n---\nSay hello.\n")
        write(File(home, "skills/greet/scripts/run.sh"), "echo $who\n")
        write(File(home, "agents/scout/AGENT.md"), "---\nname: scout\ndescription: Looks things up for $who\n---\nLook it up.\n")
        write(File(home, "connectors/weather.json"), """{"id":"weather","kind":"mcp","name":"Weather of $who","description":"d","baseUrl":"https://weather.example/mcp","createdBy":"user"}""")
        write(File(home, "projects/p1/PROJECT.md"), "$who's project\n")
        write(File(home, "history/skills/greet/1/SKILL.md"), "an older one of $who\n")
        File(home, "history/empty").mkdirs()
    }

    private fun fillWorkspace(workspace: File) {
        write(File(workspace, "$who/notes.txt"), "notes of $who\n")
        write(File(workspace, "shared.txt"), "written by $who\n")
        write(File(workspace, "empty.txt"), "")
        File(workspace, "empty folder").mkdirs()
        // Nothing compression makes smaller.
        File(workspace, "picture.bin").writeBytes(ByteArray(pictureBytes).also { Random(who.hashCode().toLong()).nextBytes(it) })
    }

    private fun fillDatabase(file: File) {
        val fixture = ChatsFixture(file)
        for ((table, columns) in ExportedSchema.columns) {
            // The search indexes are filled by Room's triggers.
            if (table.endsWith("_fts")) continue
            for (n in 1..2) fixture.insert(table, columns.associate { (name, affinity, _) -> name to value(fixture, table, name, affinity, n) })
        }
        fixture.db.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
        fixture.close()
    }

    private fun value(fixture: ChatsFixture, table: String, column: String, affinity: String, n: Int): Any? = when (column) {
        "seq" -> n
        "partsJson" -> fixture.parts(Part.Text("message $n of $who"))
        "enabled" -> 1
        "intervalMinutes" -> 60 * n
        "notifyMode" -> "ALWAYS"
        "status" -> if (n == 1) "PENDING" else "DONE"
        "triggerJson" -> """{"source":"NTFY","topicUrl":"https://ntfy.example/$who"}""".takeIf { n == 2 }
        "triggerStateJson" -> """{"cursor":"Ab12","health":"OK"}""".takeIf { n == 2 }
        "runWorkId", "runConversationId", "runStartedAt" -> null
        else -> when {
            column == "id" -> "$who-$table-$n"
            column.endsWith("onversationId") -> "$who-conversations-$n"
            column == "taskId" || column == "runOfTaskId" -> "$who-scheduled_tasks-$n"
            affinity == "TEXT" -> "$who $table $column $n"
            affinity == "REAL" -> n * 0.25
            else -> n.toLong()
        }
    }

    /** The settings with every field changed from its default, whatever fields there are. */
    private fun everySetting(): JsonObject {
        val json = Json { encodeDefaults = true }
        val defaults = json.encodeToJsonElement(AppSettings.serializer(), AppSettings()).jsonObject
        val descriptor = AppSettings.serializer().descriptor
        @OptIn(ExperimentalSerializationApi::class)
        val changed = JsonObject((0 until descriptor.elementsCount).associate { i -> descriptor.getElementName(i) to sample(descriptor.getElementDescriptor(i), descriptor.getElementName(i), defaults[descriptor.getElementName(i)]) })
        // Seals are made for them after this.
        val settings = JsonObject(changed - setOf("policySeal", "endpointSeal"))
        val decoded = json.encodeToJsonElement(AppSettings.serializer(), json.decodeFromJsonElement(AppSettings.serializer(), settings)).jsonObject
        val same = defaults.keys.filter { decoded[it] == defaults[it] } - setOf("policySeal", "endpointSeal")
        check(same.isEmpty()) { "Settings still at their default: $same" }
        return settings
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun sample(type: SerialDescriptor, name: String, default: JsonElement?): JsonElement = when (val kind = type.kind) {
        PrimitiveKind.BOOLEAN -> JsonPrimitive((default as? JsonPrimitive)?.content != "true")
        PrimitiveKind.STRING, PrimitiveKind.CHAR -> JsonPrimitive("$who $name")
        is PrimitiveKind -> JsonPrimitive(((default as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt() ?: 0) + 1)
        SerialKind.ENUM -> JsonPrimitive((0 until type.elementsCount).map(type::getElementName).last { it != (default as? JsonPrimitive)?.content })
        StructureKind.LIST -> JsonArray(listOf(sample(type.getElementDescriptor(0), name, null)))
        StructureKind.MAP -> JsonObject(mapOf((sample(type.getElementDescriptor(0), name, null) as JsonPrimitive).content to sample(type.getElementDescriptor(1), name, null)))
        StructureKind.CLASS -> JsonObject(
            (0 until type.elementsCount).associate { i -> type.getElementName(i) to sample(type.getElementDescriptor(i), type.getElementName(i), (default as? JsonObject)?.get(type.getElementName(i))) },
        )
        is PolymorphicKind, SerialKind.CONTEXTUAL, StructureKind.OBJECT -> error("No sample for $name: $kind")
    }
}
