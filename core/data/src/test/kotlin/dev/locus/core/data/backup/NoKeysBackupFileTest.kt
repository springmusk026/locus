package dev.locus.core.data.backup

import dev.locus.core.agent.home.AgentHome
import dev.locus.core.model.ConnectorSealFormat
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
import java.util.Base64
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The finished file of a backup without keys (#827): made by the real writer, plain and through BackupCrypto, then
 * unpacked. No made-up key, nor any distinctive part of one, is in any entry, read raw, JSON-unescaped, percent- or
 * base64-decoded; and a real restore of it still reads every connector, with its harmless options.
 */
class NoKeysBackupFileTest {
    @get:Rule val tmp = TemporaryFolder()

    private val k = "a8f3k2m9x1"
    private val brave = "BSAq7dK2mZx9Lw4TnV8cRy3H"
    private val botToken = "AAH" + "x7Kp2mQ9vL4nR8tW3yZ6bC1dF5gJ0hSe"
    private val sk = "sk-" + "madeUpKey0123456789abcdef"
    private val ghp = "ghp_" + "madeUpToken0123456789ABCDEFabcdef"
    private val slack = "xox" + "b-1234567890-madeupvalue"
    private val password = "correct horse battery".toCharArray()

    /** Every made-up key in the home below, then each distinctive word of the multi-word ones. */
    private val secrets = listOf(k, brave, botToken, sk, ghp, slack, "hunter2", "t0k3nv4lue", "12345678", "dXNlcjpodW50ZXIy") +
        listOf("correct", "horse", "battery", "blue", "river", "stone")

    private val commandLine = "npx -y @brave/brave-search-mcp-server --max-tokens 4096 --api-key-file /run/k --port 8080 " +
        "--header=\"Authorization: Bearer $k\" --config '{\"apiKey\": \"$brave\"}' -p hunter2 --token=\"Bearer $k\" " +
        "AUTHORIZATION=Bearer $k --password \"correct horse battery\" DB_PASSWORD='blue river stone' --pin 12345678 " +
        "-H \"Proxy-Authorization: Basic dXNlcjpodW50ZXIy\" -e GITHUB_TOKEN=$ghp --secret \${S:-t0k3nv4lue} $sk"

    private val argList = listOf(
        "--header=\"Authorization: Bearer $k\"", "--config", "{\"apiKey\": \"$brave\"}", "https://api.telegram.org/bot123456789:$botToken/",
        "-p", "hunter2", "--password", "correct horse battery", "DB_PASSWORD='blue river stone'", "--note", "use $slack here",
        "--session", "stdio", "/workspace",
    )

    private fun local(id: String, name: String, command: String, args: List<String>) = JsonObject(
        mapOf(
            "id" to JsonPrimitive(id), "kind" to JsonPrimitive("mcp"), "name" to JsonPrimitive(name),
            "description" to JsonPrimitive("Local MCP server, run in Linux."),
            "local" to JsonObject(mapOf("command" to JsonPrimitive(command), "args" to JsonArray(args.map(::JsonPrimitive)))),
            "createdBy" to JsonPrimitive("user"),
        ),
    ).toString()

    private val braveFile get() = local("brave", "Brave", commandLine, argList)
    private val plainFile = local("plain", "Plain", "npx -y @acme/mcp-server --max-tokens 4096 --tokenizer cl100k --auth none", listOf("--port", "8080", "/workspace"))
    private val zapFile = """{"id":"zap","kind":"mcp","name":"Zap","description":"Uses $ghp for GitHub.",""" +
        """"baseUrl":"https://me:hunter2@mcp.example/s/a1B2c3D4e5F6g7H8i9J0k/mcp?api%5Fkey=$k&ref=$slack&next=https%3A%2F%2Fu%3A$k%40y.example#access_token=$k","createdBy":"user"}"""

    private fun home(): File {
        val home = tmp.newFolder("agent-home")
        File(home, "connectors").mkdirs()
        File(home, "connectors/brave.json").writeText(braveFile)
        File(home, "connectors/zap.json").writeText(zapFile)
        File(home, "connectors/plain.json").writeText(plainFile)
        // What ConnectorSeal writes: each file's SHA-256, from which a short password could be guessed offline.
        val seal = listOf("brave", "zap", "plain").joinToString(",", "{\"connectors\":{", "},\"mac\":\"m\"}") {
            "\"$it\":\"${ConnectorSealFormat.sha256(File(home, "connectors/$it.json").readBytes())}\""
        }
        File(home, "connectors/.seal").writeText(seal)
        File(home, "connectors-drafts").mkdirs()
        File(home, "connectors-drafts/brave.json").writeText(braveFile)
        File(home, "history/connectors").mkdirs()
        File(home, "history/connectors/1-brave.json").writeText(braveFile)
        File(home, "history/connectors/2-zap.json").writeText(zapFile)
        return home
    }

    private fun fakeDatabase(): File = File(tmp.newFolder(), "locus.db").apply {
        val bytes = ByteArray(4096)
        "SQLite format 3\u0000".encodeToByteArray().copyInto(bytes)
        bytes[63] = 1
        writeBytes(bytes)
    }

    private fun plan(home: File, vault: Map<String, String>? = null) =
        BackupArchive.plan(BackupSources(fakeDatabase(), settingsFile = null, agentHome = home, workspace = null, vault = vault))

    private fun manifest(plan: BackupArchive.Plan) = BackupManifest(appVersion = "0", appVersionCode = 1, schemaVersion = 1, createdAt = 0, sections = plan.sections)

    private fun plainZip(home: File): ByteArray {
        val plan = plan(home)
        return ByteArrayOutputStream().also { BackupArchive.write(it, plan, manifest(plan)) }.toByteArray()
    }

    private fun encrypted(home: File): ByteArray {
        val plan = plan(home)
        val out = ByteArrayOutputStream()
        BackupCrypto.encrypt(out, password, iterations = TEST_ITERATIONS).use { BackupArchive.write(it, plan, manifest(plan)) }
        return out.toByteArray()
    }

    private fun decrypted(file: ByteArray): ByteArray {
        val opened = BackupCrypto.open(ByteArrayInputStream(file))
        return BackupCrypto.decrypt(opened, BackupCrypto.unlock(opened, password)).readBytes()
    }

    private fun entries(zip: ByteArray): Map<String, ByteArray> = ZipInputStream(ByteArrayInputStream(zip)).use { z ->
        generateSequence { z.nextEntry }.associate { it.name to z.readBytes() }
    }

    /** What [bytes] can be read as: raw, with JSON strings unescaped, percent-decoded, and each base64 run decoded. */
    private fun readings(bytes: ByteArray): List<String> {
        val raw = bytes.decodeToString()
        val json = runCatching { strings(Json.parseToJsonElement(raw)).joinToString("\n") }.getOrDefault("")
        val runs = BASE64_RUN.findAll(raw + "\n" + json).flatMap { m ->
            listOf(Base64.getDecoder(), Base64.getUrlDecoder()).mapNotNull { d -> runCatching { d.decode(m.value.padEnd((m.value.length + 3) / 4 * 4, '=')).decodeToString() }.getOrNull() }
        }
        return listOf(raw, json, percentDecoded(raw), percentDecoded(json)) + runs
    }

    private fun strings(e: JsonElement): List<String> = when (e) {
        is JsonObject -> e.keys.toList() + e.values.flatMap(::strings)
        is JsonArray -> e.flatMap(::strings)
        is JsonPrimitive -> listOf(e.content)
    }

    private fun percentDecoded(text: String): String {
        var out = text
        repeat(2) { out = PERCENT.replace(out) { m -> m.groupValues[1].toInt(16).toChar().toString() } }
        return out
    }

    private fun assertNoKeys(entries: Map<String, ByteArray>) {
        for ((name, bytes) in entries) {
            val texts = listOf(name) + readings(bytes)
            for (secret in secrets) {
                val escaped = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(secret)).removeSurrounding("\"")
                texts.forEach { text -> assertFalse(secret in text || escaped in text, "$secret in $name: $text") }
            }
        }
    }

    @Test
    fun `no key is anywhere in a backup without keys, plain or encrypted`() {
        val home = home()
        val plain = entries(plainZip(home))
        assertTrue(plain.keys.containsAll(listOf("agent-home/connectors/brave.json", "agent-home/connectors-drafts/brave.json", "agent-home/history/connectors/1-brave.json", "agent-home/history/connectors/2-zap.json")))
        assertNoKeys(plain)
        assertNoKeys(entries(decrypted(encrypted(home))))
        // The home on the phone keeps its keys.
        assertEquals(braveFile, File(home, "connectors/brave.json").readText())
    }

    @Test
    fun `the connector seal, which hashes each file as it was, is left out without keys and kept with them`() {
        val home = home()
        assertFalse("agent-home/connectors/.seal" in entries(plainZip(home)))
        val plan = plan(home, vault = mapOf("a" to "b"))
        val withKeys = entries(ByteArrayOutputStream().also { BackupArchive.write(it, plan, manifest(plan)) }.toByteArray())
        assertEquals(File(home, "connectors/.seal").readText(), withKeys.getValue("agent-home/connectors/.seal").decodeToString())
    }

    @Test
    fun `a restore of it reads every connector, keeps harmless options and names the ones to type in again`() {
        val home = home()
        val file = encrypted(home)
        val phone = tmp.newFolder("phone")
        val restore = PendingRestore(
            File(phone, "no_backup/restore"), File(phone, "databases/locus.db"), File(phone, "files/datastore/settings.json"),
            File(phone, "files/agent-home"), File(phone, "files/workspace"), File(phone, "files/datastore/secrets.enc"),
        )
        val opened = BackupCrypto.open(ByteArrayInputStream(file))
        BackupArchive.extract(BackupCrypto.decrypt(opened, BackupCrypto.unlock(opened, password)), restore.staged, 1, NO_DATABASE_CHECK)
        restore.noteMissingConnectors()
        restore.markReady()
        assertTrue(restore.apply())

        val restored = AgentHome(restore.agentHome)
        val active = restored.connectors().associateBy { it.id }
        assertEquals(setOf("brave", "zap", "plain"), active.keys)
        assertEquals(listOf("brave"), restored.connectorDrafts().map { it.id })
        val braveLocal = assertNotNull(active.getValue("brave").local)
        listOf("npx -y @brave/brave-search-mcp-server --max-tokens 4096 --api-key-file /run/k --port 8080 ").forEach {
            assertTrue(braveLocal.command.startsWith(it), braveLocal.command)
        }
        assertEquals(listOf("--session", "stdio", "/workspace"), braveLocal.args.takeLast(3))
        assertEquals("npx -y @acme/mcp-server --max-tokens 4096 --tokenizer cl100k --auth none", active.getValue("plain").local?.command)
        assertEquals(listOf("--port", "8080", "/workspace"), active.getValue("plain").local?.args)
        assertTrue(active.getValue("zap").baseUrl.startsWith("https://mcp.example/s/REMOVED/mcp?"), active.getValue("zap").baseUrl)

        // The notice names the active connectors something was left out of, not the harmless one.
        assertEquals(listOf("Brave", "Zap"), restore.missingConnectors())
    }

    @Test
    fun `a connector file that can't be read whole never goes in raw`() {
        val home = tmp.newFolder("agent-home")
        File(home, "connectors").mkdirs()
        fun connector(local: String) = """{"id":"x","kind":"mcp","name":"X","description":"d","local":$local,"createdBy":"user"}"""
        File(home, "connectors/text.json").writeText("npx srv --token $k")
        File(home, "connectors/list.json").writeText("[\"npx srv --token $k\"]")
        File(home, "connectors/args.json").writeText(connector("""{"command":"npx srv","args":["--pin",12345678,{"x":"$k"},"/workspace"]}"""))
        File(home, "connectors/command.json").writeText(connector("""{"command":["npx","--token","$k"],"args":["/workspace"]}"""))
        File(home, "connectors/argsobject.json").writeText(connector("""{"command":"npx srv","args":{"token":"$k"}}"""))
        File(home, "connectors/local.json").writeText(connector("\"npx srv --token $k\""))
        File(home, "connectors/address.json").writeText("""{"id":"y","kind":"mcp","name":"Y","description":"d","baseUrl":{"u":"https://u:$k@x.example"}}""")

        val out = entries(plainZip(home))
        assertNull(out["agent-home/connectors/text.json"], "not JSON at all: left out")
        assertNull(out["agent-home/connectors/list.json"], "not a connector object: left out")
        out.values.forEach { bytes -> listOf(k, "12345678").forEach { assertFalse(it in bytes.decodeToString(), "$it in ${bytes.decodeToString()}") } }
        val args = Json.parseToJsonElement(out.getValue("agent-home/connectors/args.json").decodeToString()) as JsonObject
        assertEquals("""["--pin","REMOVED","REMOVED","/workspace"]""", (args["local"] as JsonObject)["args"].toString())
        val command = Json.parseToJsonElement(out.getValue("agent-home/connectors/command.json").decodeToString()) as JsonObject
        assertEquals("""{"args":["/workspace"]}""", command["local"].toString())
        val argsObject = Json.parseToJsonElement(out.getValue("agent-home/connectors/argsobject.json").decodeToString()) as JsonObject
        assertEquals("""{"command":"npx srv"}""", argsObject["local"].toString())
        assertFalse("local" in (Json.parseToJsonElement(out.getValue("agent-home/connectors/local.json").decodeToString()) as JsonObject))
        assertFalse("baseUrl" in (Json.parseToJsonElement(out.getValue("agent-home/connectors/address.json").decodeToString()) as JsonObject))
    }

    @Test
    fun `a connector file whose cleaning fails is left out, never copied as it was`() {
        val home = tmp.newFolder("agent-home")
        File(home, "connectors").mkdirs()
        val file = File(home, "connectors/zap.json").apply { writeText(zapFile) }
        val item = BackupArchive.Item("agent-home/connectors/zap.json", file, file.length())
        assertNull(ConnectorAddresses.withoutKeys(item) { error("can't read it") })
        // Other files are copied as they are.
        val notes = File(home, "notes.json").apply { writeText("{}") }
        val other = BackupArchive.Item("agent-home/notes.json", notes, notes.length())
        assertSame(other, ConnectorAddresses.withoutKeys(other) { error("never called") })
    }

    @Test
    fun `an address and a description lose what SecretScrubber finds`() {
        val out = entries(plainZip(home())).getValue("agent-home/connectors/zap.json").decodeToString()
        listOf(ghp, slack, k, "hunter2").forEach { assertFalse(it in out, "$it in $out") }
        assertTrue("\"description\":\"Uses REMOVED for GitHub.\"" in out, out)
    }

    private companion object {
        val BASE64_RUN = Regex("[A-Za-z0-9+/_-]{8,}+={0,2}")
        val PERCENT = Regex("%([0-9A-Fa-f]{2})")

        /** The reader's floor, as BackupTest uses, to stay fast. */
        const val TEST_ITERATIONS = 10_000
    }
}
