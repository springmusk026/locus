package dev.locus.core.data.backup

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.database.DatabaseBackup
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A backup without keys made, encrypted and restored from [live]; the restored database file. Shared by the #847 tests. */
internal fun restoredWithoutKeys(tmp: TemporaryFolder, live: File, vault: List<String> = emptyList()): File {
    val scratch = tmp.newFolder()
    val snapshot = File(scratch, DatabaseBackup.NAME)
    DatabaseBackup.snapshotFile(live, snapshot)
    val db = SnapshotCleaner(vault).clean(snapshot).file
    val plan = BackupArchive.plan(BackupSources(db, null, tmp.newFolder(), null, vault = null, cleaning = BackupCleaning.create(vault, File(scratch, "copies"))))
    val manifest = BackupManifest(appVersion = "0", appVersionCode = 1, schemaVersion = ExportedSchema.version, createdAt = 0, sections = plan.sections)
    val password = "correct horse battery".toCharArray()
    val out = ByteArrayOutputStream()
    BackupCrypto.encrypt(out, password, iterations = 10_000).use { BackupArchive.write(it, plan, manifest) }
    val opened = BackupCrypto.open(ByteArrayInputStream(out.toByteArray()))
    val staged = tmp.newFolder()
    BackupArchive.extract(BackupCrypto.decrypt(opened, BackupCrypto.unlock(opened, password)), staged, ExportedSchema.version, RestoredDatabaseCheck()::problems)
    return File(staged, BackupArchive.DATABASE_ENTRY)
}

/**
 * Chat Completions payloads in a backup without keys (#847): DeepSeek refuses a request with tools when an earlier
 * assistant turn lacks its `reasoning_content`, so the payload is cleaned in place, never dropped for a change in the
 * parts. Checked on the request Locus builds from the restored database.
 */
class NoKeysChatPayloadsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val userKey = "sk-" + "User1a8F3k2M9x1Lq7Wz4Rt6"
    private val argKey = "sk-" + "Args2a8F3k2M9x1Lq7Wz4Rt6"
    private val resultKey = "sk-" + "Rslt3a8F3k2M9x1Lq7Wz4Rt6"
    private val thinkKey = "sk-" + "Thnk4a8F3k2M9x1Lq7Wz4Rt6"
    private val keys = listOf(userKey, argKey, resultKey, thinkKey)

    private fun reasoning(text: String) =
        JsonObject(mapOf("reasoning_replay" to JsonObject(mapOf("source" to JsonPrimitive("api.deepseek.com|deepseek-chat"), "field" to JsonPrimitive("reasoning_content"), "text" to JsonPrimitive(text))))).toString()

    /** A DeepSeek chat with a call and its result; keys where [everywhere] says, else only in the user's message. */
    private fun ChatsFixture.deepseek(chat: String, everywhere: Boolean) {
        chat(chat)
        message(chat, "USER", parts(Part.Text("Deploy with $userKey")), search = "Deploy with $userKey")
        val args = if (everywhere) """{"command":"deploy --token $argKey"}""" else """{"command":"deploy"}"""
        val think = if (everywhere) "I will pass $thinkKey to deploy." else "I will run deploy."
        message(chat, "ASSISTANT", parts(Part.Reasoning(think), Part.ToolCall("call_${chat}1", "run_command", args)), "OPENAI_CHAT", reasoning(think))
        message(chat, "TOOL", parts(Part.ToolResult("call_${chat}1", "run_command", if (everywhere) "deployed, token $resultKey" else "deployed")))
        message(chat, "ASSISTANT", parts(Part.Reasoning("Report it."), Part.Text("Done.")), "OPENAI_CHAT", reasoning("Report it."), "Done.")
    }

    private fun messages(db: File, chat: String): List<Message> {
        val c = BundledSQLiteDriver().open(db.path, SQLITE_OPEN_READONLY)
        return try {
            c.prepare("SELECT id, role, partsJson, createdAt, format, rawPayload FROM messages WHERE conversationId = ? ORDER BY seq").use { s ->
                s.bindText(1, chat)
                buildList {
                    while (s.step()) {
                        add(Message(s.getText(0), chat, Role.valueOf(s.getText(1)), ConversationRepository.json.decodeFromString(ConversationRepository.partsSerializer, s.getText(2)), s.getLong(3), if (s.isNull(4)) null else ApiFormat.valueOf(s.getText(4)), if (s.isNull(5)) null else s.getText(5)))
                    }
                }
            }
        } finally {
            c.close()
        }
    }

    private fun assistants(body: JsonElement): List<JsonObject> =
        ((body as JsonObject)["messages"] as JsonArray).map { it as JsonObject }.filter { (it["role"] as JsonPrimitive).content == "assistant" }

    private fun live(block: ChatsFixture.() -> Unit): File = ChatsFixture(File(tmp.newFolder(), "locus.db")).run { block(); close(); file }

    @Test
    fun `a DeepSeek chat with keys everywhere keeps reasoning on every turn, with no key in the request`() {
        val db = restoredWithoutKeys(tmp, live { deepseek("k", everywhere = true) })
        val messages = messages(db, "k")
        val body = AdapterRequests.body(ApiFormat.OPENAI_CHAT, messages, "https://api.deepseek.com", "deepseek-chat")
        val turns = assistants(body)
        assertEquals(2, turns.size)
        turns.forEach { assertTrue((it["reasoning_content"] as? JsonPrimitive)?.content?.isNotEmpty() == true, it.toString()) }
        assertTrue("[secret]" in (turns[0]["reasoning_content"] as JsonPrimitive).content)
        keys.forEach { assertFalse(it in body.toString(), "$it in $body") }
        val (calls, results) = AdapterRequests.pairs(ApiFormat.OPENAI_CHAT, body)
        assertEquals(listOf("call_k1"), calls)
        assertEquals(calls, results)
    }

    @Test
    fun `a DeepSeek chat where only the user's message held a key sends its reasoning byte for byte`() {
        val file = live { deepseek("l", everywhere = false) }
        val before = messages(file, "l").filter { it.role == Role.ASSISTANT }.map { it.rawPayload }
        val db = restoredWithoutKeys(tmp, file)
        val after = messages(db, "l")
        assertEquals(before, after.filter { it.role == Role.ASSISTANT }.map { it.rawPayload })
        val body = AdapterRequests.body(ApiFormat.OPENAI_CHAT, after, "https://api.deepseek.com", "deepseek-chat")
        assertEquals(listOf("I will run deploy.", "Report it."), assistants(body).map { (it["reasoning_content"] as JsonPrimitive).content })
        assertFalse(userKey in body.toString())
    }

    @Test
    fun `OpenRouter's signed details after an earlier change are dropped and the request stays valid`() {
        val signed = """{"reasoning_replay":{"source":"openrouter.ai|anthropic/claude-opus-5-5","details":[{"type":"reasoning.text","text":"Plan.","signature":"EqQBsig","index":0}]}}"""
        val unsigned = """{"reasoning_replay":{"source":"openrouter.ai|anthropic/claude-opus-5-5","field":"reasoning","text":"Plan."}}"""
        val db = restoredWithoutKeys(
            tmp,
            live {
                chat("o")
                message("o", "USER", parts(Part.Text("Use $userKey")), search = "Use $userKey")
                message("o", "ASSISTANT", parts(Part.ToolCall("call_o1", "run_command", """{"command":"ls"}""")), "OPENAI_CHAT", signed)
                message("o", "TOOL", parts(Part.ToolResult("call_o1", "run_command", "a.txt")))
                message("o", "ASSISTANT", parts(Part.Text("One file.")), "OPENAI_CHAT", unsigned, "One file.")
            },
        )
        val messages = messages(db, "o")
        assertEquals(listOf(null, unsigned), messages.filter { it.role == Role.ASSISTANT }.map { it.rawPayload })
        val body = AdapterRequests.body(ApiFormat.OPENAI_CHAT, messages, "https://openrouter.ai/api/v1", "anthropic/claude-opus-5-5")
        assertFalse("reasoning_details" in body.toString() || "EqQBsig" in body.toString(), body.toString())
        val (calls, results) = AdapterRequests.pairs(ApiFormat.OPENAI_CHAT, body)
        assertEquals(listOf("call_o1"), calls)
        assertEquals(calls, results)
        assertFalse(userKey in body.toString())
    }

    @Test
    fun `on Gemini's compatible endpoint a call's signature survives a cleaned message`() {
        val extras = """{"tool_call_extra_content":{"call_g1":{"google":{"thought_signature":"CiQBsignature"}}}}"""
        val db = restoredWithoutKeys(
            tmp,
            live {
                chat("g")
                message("g", "USER", parts(Part.Text("List")), search = "List")
                message("g", "ASSISTANT", parts(Part.Text("Using $userKey"), Part.ToolCall("call_g1", "run_command", """{"command":"ls --token $argKey"}""")), "OPENAI_CHAT", extras, "Using $userKey")
                message("g", "TOOL", parts(Part.ToolResult("call_g1", "run_command", "a.txt")))
            },
        )
        val messages = messages(db, "g")
        assertEquals(extras, messages[1].rawPayload)
        val body = AdapterRequests.body(ApiFormat.OPENAI_CHAT, messages, "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3-pro")
        assertTrue("CiQBsignature" in body.toString(), body.toString())
        listOf(userKey, argKey).forEach { assertFalse(it in body.toString()) }
        assertEquals(listOf("call_g1"), AdapterRequests.pairs(ApiFormat.OPENAI_CHAT, body).first)
    }

    @Test
    fun `a call's extra content that holds a key loses only that call's entry`() {
        val raw = """{"tool_call_extra_content":{"a":{"google":{"thought_signature":"ok1"}},"b":{"note":"$userKey"}}}"""
        val kept = RawPayloads.chatCompletions(raw, changedBefore = false, BackupText(emptyList()))!!.raw!!
        assertTrue("ok1" in kept && "\"b\"" !in kept, kept)
        // A shape it doesn't know is the caller's to decide (dropped when it holds a key); one with nothing to clean stays.
        assertEquals(null, RawPayloads.chatCompletions("""{"other":1}""", changedBefore = true, BackupText(emptyList())))
        assertEquals("""{"other":1}""", RawPayloads.chatCompletions("""{"other":1}""", changedBefore = false, BackupText(emptyList()))?.raw)
    }
}
