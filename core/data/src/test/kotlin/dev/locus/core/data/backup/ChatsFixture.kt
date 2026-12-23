package dev.locus.core.data.backup

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.model.Part
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/** The newest schema Room exported (core/database/schemas), as SQL and as each table's TEXT columns. */
internal object ExportedSchema {
    private val dir = File("../database/schemas/dev.locus.core.database.LocusDatabase")
    val file: File get() = dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().maxBy { it.nameWithoutExtension.toInt() }
    private val database by lazy { Json.parseToJsonElement(file.readText()).jsonObject.getValue("database").jsonObject }
    val version: Int get() = database.getValue("version").jsonPrimitive.content.toInt()
    val identityHash: String get() = database.getValue("identityHash").jsonPrimitive.content
    private val entities get() = database.getValue("entities").jsonArray.map { it.jsonObject }

    /** Each table's columns: name to (affinity, not null, default). */
    val columns: Map<String, List<Triple<String, String, Boolean>>> by lazy {
        entities.associate { e ->
            e.getValue("tableName").jsonPrimitive.content to e.getValue("fields").jsonArray.map { f ->
                val o = f.jsonObject
                Triple(o.getValue("columnName").jsonPrimitive.content, o.getValue("affinity").jsonPrimitive.content, o["notNull"]?.jsonPrimitive?.content == "true" && o["defaultValue"] == null)
            }
        }
    }

    /** What Room runs to create the database, in order. */
    val statements: List<String> by lazy {
        entities.flatMap { e ->
            val table = e.getValue("tableName").jsonPrimitive.content
            (listOf(e.getValue("createSql").jsonPrimitive.content) +
                (e["indices"] as? JsonArray).orEmpty().map { it.jsonObject.getValue("createSql").jsonPrimitive.content } +
                (e["contentSyncTriggers"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content })
                .map { it.replace("\${TABLE_NAME}", table) }
        } + database.getValue("setupQueries").jsonArray.map { it.jsonPrimitive.content } + "PRAGMA user_version = $version"
    }
}

/**
 * A live database as Room keeps it (WAL, its triggers and indexes), made from [ExportedSchema], with rows of every kind
 * and a distinct made-up key in every place a key can be typed, proposed or printed.
 */
internal class ChatsFixture(val file: File) {
    private val driver = BundledSQLiteDriver()
    val db: SQLiteConnection = driver.open(file.path).also { c ->
        c.prepare("PRAGMA journal_mode = WAL").use { it.step() }
        ExportedSchema.statements.forEach(c::execSQL)
    }

    /** Every planted key, by where it is. */
    val keys = linkedMapOf<String, String>()

    /** A vault value, planted where the patterns wouldn't find it. */
    val vaultValue = "Vault" + "Only-77xq-Plover"

    /** What a connector's cleaning removes (not key-shaped), repeated elsewhere in its chat. */
    val connectorPassword = "hunter2" + "xyzw"

    /** A distinct key for [place], of a shape the scrubber knows: `sk-` and 24 letters and digits. */
    fun key(place: String): String = keys.getOrPut(place) { "sk-" + "K" + (keys.size + 10) + "a8F3k2M9x1Lq7Wz4Rt6Yb5" }

    private val json = ConversationRepository.json

    fun parts(vararg parts: Part): String = json.encodeToString(ConversationRepository.partsSerializer, parts.toList())

    /** Inserts [values] into [table], other NOT NULL columns without a default filled with 0 or "". */
    fun insert(table: String, values: Map<String, Any?>) {
        val missing = ExportedSchema.columns.getValue(table).filter { (name, _, required) -> required && name !in values && name != "seq" }
        val all = values + missing.associate { (name, affinity, _) -> name to (if (affinity == "TEXT") "" else 0L) }
        db.prepare("INSERT INTO `$table` (${all.keys.joinToString { "`$it`" }}) VALUES (${all.keys.joinToString { "?" }})").use { s ->
            all.values.forEachIndexed { i, v ->
                when (v) {
                    null -> s.bindNull(i + 1)
                    is String -> s.bindText(i + 1, v)
                    is Boolean -> s.bindLong(i + 1, if (v) 1 else 0)
                    is Number -> s.bindLong(i + 1, v.toLong())
                    else -> error("Can't bind $v")
                }
            }
            s.step()
        }
    }

    private var seq = 0L

    fun chat(id: String, title: String = "Chat $id", systemPrompt: String = "You are Locus.") =
        insert("conversations", mapOf("id" to id, "title" to title, "systemPrompt" to systemPrompt, "createdAt" to 1L, "updatedAt" to 1L))

    fun message(chat: String, role: String, partsJson: String, format: String? = null, raw: String? = null, search: String? = null): String {
        val id = "$chat-m${++seq}"
        insert(
            "messages",
            mapOf(
                "id" to id, "conversationId" to chat, "role" to role, "partsJson" to partsJson, "createdAt" to seq, "format" to format,
                "rawPayload" to raw, "searchText" to search, "usageJson" to """{"input":10,"output":5}""", "model" to "claude-opus-5-5",
            ),
        )
        return id
    }

    fun audit(chat: String, callId: String, tool: String, arguments: String, result: String) = insert(
        "audit_log",
        mapOf("id" to "a-$callId", "conversationId" to chat, "callId" to callId, "toolName" to tool, "argumentsJson" to arguments, "decision" to "ALLOWED", "resultPreview" to result, "isError" to false, "startedAt" to 1L, "finishedAt" to 2L),
    )

    fun close() = db.close()

    companion object {
        fun string(s: String) = JsonPrimitive(s).toString()
        fun obj(vararg pairs: Pair<String, Any>) = JsonObject(pairs.associate { (k, v) -> k to if (v is String) JsonPrimitive(v) else v as kotlinx.serialization.json.JsonElement }).toString()
    }
}
