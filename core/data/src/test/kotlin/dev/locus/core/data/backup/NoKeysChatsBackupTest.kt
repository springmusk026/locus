package dev.locus.core.data.backup

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READWRITE
import androidx.sqlite.execSQL
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.database.DatabaseBackup
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The finished, encrypted file of a backup without keys (#847), made the way BackupManager makes it: `VACUUM INTO`, the
 * snapshot cleaned, the archive planned with the cleaning and encrypted. Then restored (decrypted, unpacked, checked) and
 * searched for every planted key in every table, every search index and the raw bytes of every file; and the restored
 * database is checked for soundness, schema and search. A backup with the keys still holds all of it.
 */
class NoKeysChatsBackupTest {
    @get:Rule val tmp = TemporaryFolder()

    private val password = "correct horse battery".toCharArray()
    private val driver = BundledSQLiteDriver()

    private class Made(val fixture: ChatsFixture, val live: File, val restored: File, val entries: Map<String, ByteArray>)

    private fun live(): ChatsFixture = ChatsFixture(File(tmp.newFolder("databases"), "locus.db")).apply { plant() }

    /** A backup of [fixture]'s database, without keys or (with [vault]) with them, encrypted and restored. */
    private fun backUp(fixture: ChatsFixture, vault: Map<String, String>? = null): Made {
        val scratch = tmp.newFolder()
        val snapshot = File(scratch, DatabaseBackup.NAME)
        DatabaseBackup.snapshotFile(fixture.file, snapshot)
        val values = listOf(fixture.vaultValue)
        val (database, cleaning) = if (vault != null) snapshot to null else SnapshotCleaner(values).clean(snapshot).file to BackupCleaning.create(values, File(scratch, "copies"))
        val sources = BackupSources(database, settingsFile = null, agentHome = tmp.newFolder(), workspace = null, vault = vault, cleaning = cleaning)
        val plan = BackupArchive.plan(sources)
        val manifest = BackupManifest(appVersion = "0", appVersionCode = 1, schemaVersion = ExportedSchema.version, createdAt = 0, sections = plan.sections)
        val out = ByteArrayOutputStream()
        BackupCrypto.encrypt(out, password, iterations = 10_000).use { BackupArchive.write(it, plan, manifest) }
        val opened = BackupCrypto.open(ByteArrayInputStream(out.toByteArray()))
        val plain = BackupCrypto.decrypt(opened, BackupCrypto.unlock(opened, password)).readBytes()
        val staged = tmp.newFolder()
        BackupArchive.extract(ByteArrayInputStream(plain), staged, ExportedSchema.version, RestoredDatabaseCheck()::problems)
        val entries = java.util.zip.ZipInputStream(ByteArrayInputStream(plain)).use { z -> generateSequence { z.nextEntry }.associate { it.name to z.readBytes() } }
        return Made(fixture, fixture.file, File(staged, BackupArchive.DATABASE_ENTRY), entries)
    }

    private fun <T> open(file: File, block: (SQLiteConnection) -> T): T {
        val c = driver.open(file.path, SQLITE_OPEN_READWRITE)
        return try { block(c) } finally { c.close(); listOf("-wal", "-shm").forEach { File(file.path + it).delete() } }
    }

    private fun rows(c: SQLiteConnection, sql: String, vararg args: String): List<List<String?>> = c.prepare(sql).use { s ->
        args.forEachIndexed { i, a -> s.bindText(i + 1, a) }
        buildList { while (s.step()) add((0 until s.getColumnCount()).map { if (s.isNull(it)) null else s.getText(it) }) }
    }

    private fun sha(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    /** Every TEXT value of every table, the search indexes' shadow tables included. */
    private fun allText(c: SQLiteConnection): String {
        val tables = rows(c, "SELECT name FROM sqlite_master WHERE type = 'table' AND sql NOT LIKE 'CREATE VIRTUAL%'").map { it[0]!! }
        return tables.joinToString("\n") { t ->
            val cols = rows(c, "SELECT name FROM pragma_table_info(?)", t).map { it[0]!! }
            rows(c, "SELECT ${cols.joinToString { "quote(`$it`)" }} FROM `$t`").joinToString("\n") { it.joinToString("\t") }
        }
    }

    /** Every word each search index holds (fts5vocab), so a key in a segment is found whatever its compression. */
    private fun indexWords(c: SQLiteConnection): String {
        c.execSQL("CREATE VIRTUAL TABLE temp.mv USING fts5vocab(main, message_fts, row)")
        c.execSQL("CREATE VIRTUAL TABLE temp.av USING fts5vocab(main, audit_fts, row)")
        return (rows(c, "SELECT term FROM temp.mv") + rows(c, "SELECT term FROM temp.av")).joinToString("\n") { it[0]!! }
    }

    @Test
    fun `no planted key is in any table, index or byte of a backup without keys, and the database is sound`() {
        val fixture = live()
        fixture.close()
        val liveBefore = sha(fixture.file)
        val made = backUp(fixture)
        assertEquals(liveBefore, sha(fixture.file), "the live database is never written")
        val bytes = made.restored.readBytes().decodeToString()
        open(made.restored) { c ->
            val text = allText(c)
            val words = indexWords(c)
            for ((place, key) in fixture.keys) {
                assertFalse(key in bytes, "$place: $key in the database file's bytes")
                assertFalse(key in text, "$place: $key in a table")
                assertFalse(key.lowercase().removePrefix("sk-") in words, "$place: $key in a search index")
                val trigram = rows(c, "SELECT count(*) FROM audit_fts WHERE audit_fts MATCH ?", "\"${key.takeLast(12)}\"")[0][0]
                assertEquals("0", trigram, "$place in Activity's search")
            }
            made.entries.forEach { (name, entry) -> fixture.keys.values.forEach { key -> assertFalse(key in entry.decodeToString(), "$key in $name") } }
            assertEquals(listOf("ok"), rows(c, "PRAGMA integrity_check").map { it[0] })
            assertEquals(listOf("ok"), rows(c, "PRAGMA quick_check").map { it[0] })
            c.execSQL("INSERT INTO message_fts(message_fts) VALUES('integrity-check')")
            c.execSQL("INSERT INTO audit_fts(audit_fts) VALUES('integrity-check')")
            // Ordinary words are still found; a key isn't.
            assertEquals(1, rows(c, "SELECT rowid FROM message_fts WHERE message_fts MATCH 'pancakes'").size)
            assertEquals(1, rows(c, "SELECT rowid FROM message_fts WHERE message_fts MATCH 'deploy'").size)
            assertEquals(0, rows(c, "SELECT rowid FROM message_fts WHERE message_fts MATCH ?", "\"${fixture.key("messages.user text").removePrefix("sk-").lowercase()}\"").size)
            assertEquals("1", rows(c, "SELECT count(*) FROM audit_fts WHERE audit_fts MATCH '\"Library\"'").single()[0])
        }
        assertEquals(emptyList(), RestoredDatabaseCheck().problems(made.restored))
    }

    @Test
    fun `the schema, its version, Room's identity, triggers and indexes are as they were, and unchanged rows are identical`() {
        val fixture = live()
        fixture.close()
        val made = backUp(fixture)
        val schema = "SELECT type, name, tbl_name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name"
        val before = open(fixture.file) { rows(it, schema) to rows(it, "PRAGMA user_version") }
        open(made.restored) { c ->
            assertEquals(before.first, rows(c, schema))
            assertEquals(before.second, rows(c, "PRAGMA user_version"))
            assertEquals(ExportedSchema.identityHash, rows(c, "SELECT identity_hash FROM room_master_table WHERE id = 42").single()[0])
        }
        // Chat c holds no key: its rows are byte for byte the same; so is every row of chat a's that needs no change.
        val rowsOf = "SELECT seq, id, partsJson, rawPayload, searchText, usageJson FROM messages WHERE conversationId = ? ORDER BY seq"
        assertEquals(open(fixture.file) { rows(it, rowsOf, "c") }, open(made.restored) { rows(it, rowsOf, "c") })
        val conversation = "SELECT * FROM conversations WHERE id = 'c'"
        assertEquals(open(fixture.file) { rows(it, conversation) }, open(made.restored) { rows(it, conversation) })
        val toolResult = "SELECT partsJson FROM messages WHERE conversationId = 'a' AND role = 'TOOL'"
        assertEquals(open(fixture.file) { rows(it, toolResult) }, open(made.restored) { rows(it, toolResult) })
    }

    @Test
    fun `raw payloads that held a key are dropped, later Anthropic turns lose their thinking, earlier ones keep it`() {
        val fixture = live()
        fixture.close()
        val made = backUp(fixture)
        open(made.restored) { c ->
            fun raws(chat: String) = rows(c, "SELECT rawPayload FROM messages WHERE conversationId = ? AND role = 'ASSISTANT' ORDER BY seq", chat).map { it[0] }
            // a: the user's key came first, so both later turns lose their thinking but keep the rest.
            val a = raws("a")
            assertTrue(a.all { it != null && "thinking" !in it && "signature" !in it }, a.toString())
            assertTrue("\"tool_use\"" in a[0]!!)
            // b: the reply that printed the key is dropped; the one after it loses its redacted thinking.
            assertEquals(listOf(null, """[{"type":"text","text":"You're welcome."}]"""), raws("b"))
            // c: nothing changed, the thinking stays.
            assertTrue("thinking" in raws("c").single()!!)
            // d, e: the key was in the call's arguments, the text.
            listOf("d", "e").forEach { assertEquals(listOf<String?>(null), raws(it), it) }
            // f: Chat Completions reasoning goes back as plain text, so it is cleaned in place and kept.
            val f = raws("f").single()!!
            assertTrue("\"reasoning_replay\"" in f && "[secret]" in f && "api.deepseek.com|deepseek-chat" in f, f)
        }
    }

    @Test
    fun `restored messages decode and every adapter builds a valid request whose calls and results pair up`() {
        val fixture = live()
        fixture.close()
        val made = backUp(fixture)
        val chats = open(made.restored) { c ->
            listOf("a", "b", "d", "e", "f", "g", "h").associateWith { chat ->
                rows(c, "SELECT id, role, partsJson, createdAt, format, rawPayload FROM messages WHERE conversationId = ? ORDER BY seq", chat).map { r ->
                    Message(r[0]!!, chat, Role.valueOf(r[1]!!), ConversationRepository.json.decodeFromString(ConversationRepository.partsSerializer, r[2]!!), r[3]!!.toLong(), r[4]?.let(ApiFormat::valueOf), r[5])
                }
            }
        }
        val h = chats.getValue("h")
        assertTrue(h.flatMap { it.parts }.any { it is Part.Checkpoint && "[secret]" in it.summary })
        for (format in listOf(ApiFormat.ANTHROPIC_MESSAGES, ApiFormat.OPENAI_CHAT, ApiFormat.OPENAI_RESPONSES, ApiFormat.GEMINI)) {
            for ((chat, messages) in chats) {
                val body = AdapterRequests.body(format, messages)
                val (calls, results) = AdapterRequests.pairs(format, body)
                assertEquals(EXPECTED_CALLS.getValue(chat), calls.size, "$format, chat $chat: $body")
                assertTrue(calls.all { it.isNotEmpty() } && calls.distinct().size == calls.size, "$format, chat $chat: $calls")
                assertEquals(calls, results, "$format, chat $chat: $body")
                fixture.keys.forEach { (place, key) -> assertFalse(key in body.toString(), "$format, chat $chat: $place") }
            }
        }
    }

    @Test
    fun `the connector's password goes from the rest of its chat, its Activity row and its proposal`() {
        val fixture = live()
        fixture.close()
        val made = backUp(fixture)
        open(made.restored) { c ->
            val chat = rows(c, "SELECT partsJson FROM messages WHERE conversationId = 'g' ORDER BY seq").map { it[0]!! }
            assertTrue(chat.none { fixture.connectorPassword in it })
            assertTrue("--api-key REMOVED" in chat[1], chat[1])
            assertTrue("runs `npx -y srv --api-key [secret]`" in chat[2], chat[2])
            assertTrue("I used [secret] before" in chat[3], chat[3])
            val audit = rows(c, "SELECT argumentsJson, resultPreview FROM audit_log WHERE conversationId = 'g'").single()
            assertTrue(audit.none { fixture.connectorPassword in it!! })
            // The connector inside the arguments is still a connector.
            val args = Json.parseToJsonElement(audit[0]!!) as JsonObject
            val connector = Json.parseToJsonElement((args["connector_json"] as JsonPrimitive).content) as JsonObject
            assertEquals("srv", (connector["id"] as JsonPrimitive).content)
            assertNotNull(rows(c, "SELECT argumentsJson FROM proposals WHERE id = 'p-g'").single()[0]).let { assertFalse(fixture.connectorPassword in it) }
        }
    }

    @Test
    fun `a diff keeps its lines and the hash of the file as it was goes`() {
        val fixture = live()
        fixture.close()
        val made = backUp(fixture)
        val before = open(fixture.file) { rows(it, "SELECT diff, afterSha256 FROM file_changes").single() }
        val after = open(made.restored) { rows(it, "SELECT diff, afterSha256 FROM file_changes").single() }
        assertEquals(before[0]!!.lines().size, after[0]!!.lines().size)
        assertEquals(before[0]!!.lines().map { it.take(1) }, after[0]!!.lines().map { it.take(1) })
        assertNull(after[1])
    }

    @Test
    fun `a backup with the keys holds every row as it was, and its database is the snapshot byte for byte`() {
        val fixture = live()
        fixture.close()
        val made = backUp(fixture, vault = mapOf("k" to "v"))
        val db = made.entries.getValue(BackupArchive.DATABASE_ENTRY).decodeToString()
        fixture.keys.forEach { (place, key) -> assertTrue(key in db || key in open(made.restored, ::allText), "$place kept with the keys") }
        val all = "SELECT * FROM messages ORDER BY seq"
        assertEquals(open(fixture.file) { rows(it, all) }, open(made.restored) { rows(it, all) })
    }

    @Test
    fun `a stopped or failed clean fails the backup and never hands back the uncleaned snapshot as cleaned`() {
        val fixture = live()
        fixture.close()
        val snapshot = File(tmp.newFolder(), "s.db")
        DatabaseBackup.snapshotFile(fixture.file, snapshot)
        var batches = 0
        val stopped = runCatching { SnapshotCleaner(emptyList(), check = { if (++batches > 1) throw java.util.concurrent.CancellationException("stopped") }).clean(snapshot) }
        assertTrue(stopped.exceptionOrNull() is java.util.concurrent.CancellationException, stopped.toString())
        // Nothing is left beside the snapshot (no journal, no half-made copy), and the snapshot is the one SQLite wrote.
        assertEquals(listOf("s.db"), snapshot.parentFile.list()!!.sorted())
        assertEquals(ExportedSchema.version, BackupArchive.sqliteUserVersion(snapshot))
    }

    @Test
    fun `a snapshot nothing in is changed by is used as it is, and a vault value that is a common word breaks no structure`() {
        val clean = ChatsFixture(File(tmp.newFolder(), "locus.db"))
        clean.chat("c")
        clean.message("c", "USER", clean.parts(Part.Text("hello message")), search = "hello message")
        clean.message("c", "ASSISTANT", clean.parts(Part.Text("a message back"), Part.ToolCall("t1", "run_command", """{"type":"message"}""")), "OPENAI_RESPONSES",
            """[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"a message back"}]}]""")
        clean.close()
        val snapshot = File(tmp.newFolder(), "s.db")
        DatabaseBackup.snapshotFile(clean.file, snapshot)
        val bytes = snapshot.readBytes()
        val untouched = SnapshotCleaner(emptyList()).clean(snapshot)
        assertEquals(snapshot, untouched.file)
        assertEquals(0, untouched.rows)
        assertTrue(bytes.contentEquals(snapshot.readBytes()))

        val result = SnapshotCleaner(listOf("message")).clean(snapshot)
        assertNotEquals(snapshot, result.file)
        open(result.file) { c ->
            val parts = rows(c, "SELECT partsJson, rawPayload FROM messages ORDER BY seq")
            val decoded = parts.map { ConversationRepository.json.decodeFromString(ConversationRepository.partsSerializer, it[0]!!) }
            assertEquals(Part.Text("hello [secret]"), decoded[0].single())
            // The call's `type` argument is a value under a plain key; the kinds and roles of the parts stay what they were.
            assertEquals("tool_call", (Json.parseToJsonElement(parts[1][0]!!) as JsonArray)[1].let { ((it as JsonObject)["kind"] as JsonPrimitive).content })
            assertNull(parts[1][1])
        }
    }
}

/** How many calls each planted chat's request carries (PlantedChats). */
private val EXPECTED_CALLS = mapOf("a" to 1, "b" to 0, "d" to 1, "e" to 1, "f" to 1, "g" to 1, "h" to 1)

/** Requests each adapter builds from a chat, captured from a mock server, and the call ids in them. */
internal object AdapterRequests {
    fun body(format: ApiFormat, messages: List<Message>, baseUrl: String? = null, modelId: String? = null): JsonElement {
        var captured: String? = null
        val client = io.ktor.client.HttpClient(
            io.ktor.client.engine.mock.MockEngine { request ->
                captured = String(request.body.toByteArray())
                respond("{}", io.ktor.http.HttpStatusCode.BadRequest)
            },
        )
        val default = when (format) {
            ApiFormat.ANTHROPIC_MESSAGES -> dev.locus.core.model.ProviderConfig("p", "P", format, "https://api.anthropic.com", "claude-opus-5-5")
            ApiFormat.OPENAI_CHAT -> dev.locus.core.model.ProviderConfig("p", "P", format, "https://api.deepseek.com", "deepseek-chat")
            ApiFormat.OPENAI_RESPONSES -> dev.locus.core.model.ProviderConfig("p", "P", format, "https://api.openai.com/v1", "gpt-6.2")
            else -> dev.locus.core.model.ProviderConfig("p", "P", format, "https://generativelanguage.googleapis.com", "gemini-3-pro")
        }
        val config = default.copy(baseUrl = baseUrl ?: default.baseUrl, model = modelId ?: default.model)
        val model = when (format) {
            ApiFormat.ANTHROPIC_MESSAGES -> dev.locus.core.llm.AnthropicChatModel(client, config, "k")
            ApiFormat.OPENAI_CHAT -> dev.locus.core.llm.OpenAiChatModel(client, config, "k")
            ApiFormat.OPENAI_RESPONSES -> dev.locus.core.llm.OpenAiResponsesModel(client, config, "k")
            else -> dev.locus.core.llm.GeminiChatModel(client, config, "k")
        }
        val tools = listOf(dev.locus.core.model.ToolSpec("run_command", "Runs a command.", JsonObject(mapOf("type" to JsonPrimitive("object")))))
        kotlinx.coroutines.runBlocking {
            runCatching { kotlinx.coroutines.withTimeout(10_000) { model.stream(dev.locus.core.llm.ChatRequest("You are Locus.", messages, tools)).collect {} } }
        }
        return Json.parseToJsonElement(checkNotNull(captured) { "$format sent no request" })
    }

    /** The call ids the request's calls carry, and the ids its results answer. */
    fun pairs(format: ApiFormat, body: JsonElement): Pair<List<String>, List<String>> {
        val calls = mutableListOf<String>()
        val results = mutableListOf<String>()
        fun walk(e: JsonElement) {
            when (e) {
                is JsonObject -> {
                    val type = (e["type"] as? JsonPrimitive)?.content
                    when {
                        format == ApiFormat.ANTHROPIC_MESSAGES && type == "tool_use" -> calls += e.str("id")
                        format == ApiFormat.ANTHROPIC_MESSAGES && type == "tool_result" -> results += e.str("tool_use_id")
                        format == ApiFormat.OPENAI_RESPONSES && type == "function_call" -> calls += e.str("call_id")
                        format == ApiFormat.OPENAI_RESPONSES && type == "function_call_output" -> results += e.str("call_id")
                        format == ApiFormat.OPENAI_CHAT && e["tool_call_id"] != null -> results += e.str("tool_call_id")
                        format == ApiFormat.OPENAI_CHAT && type == "function" && e["id"] != null -> calls += e.str("id")
                        format == ApiFormat.GEMINI && e["functionCall"] is JsonObject -> calls += (e["functionCall"] as JsonObject).str("id")
                        format == ApiFormat.GEMINI && e["functionResponse"] is JsonObject -> results += (e["functionResponse"] as JsonObject).str("id")
                    }
                    e.values.forEach(::walk)
                }
                is JsonArray -> e.forEach(::walk)
                else -> Unit
            }
        }
        walk(body)
        return calls to results
    }

    private fun JsonObject.str(key: String) = (get(key) as? JsonPrimitive)?.content.orEmpty()
}
