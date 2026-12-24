package dev.locus.core.data.backup

import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.database.DatabaseBackup
import dev.locus.core.model.AppSettings
import dev.locus.core.model.CustomAgent
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderDraft
import dev.locus.core.model.ToolExtra
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The review's findings on backups without keys (#847), each with the case it gave. */
class NoKeysReviewTest {
    @get:Rule val tmp = TemporaryFolder()

    private val plainKey = "Zx9" + "Plain7Key88q"

    private fun settingsJson(): String {
        val provider = """{"id":"p","name":"Gateway","format":"OPENAI_CHAT","baseUrl":"https://gateway.ai.cloudflare.com/v1/0123456789abcdef0123456789abcdef/gw/openai?key=$plainKey","model":"m"}"""
        val draft = """{"id":"d","name":"Draft sk-${"b".repeat(24)}","api":"OPENAI_RESPONSES","baseUrl":"https://u:hunter22pw@mcp.x.com/v1?api_key=$plainKey","models":["m1"],""" +
            """"headers":{"Authorization":"Bearer $plainKey","X-Org":"acme"},"fields":{"metadata":"{\"k\":\"sk-${"c".repeat(24)}\"}","user":"\"acme\""},"chatTitle":"Set up sk-proj-${"a".repeat(24)}"}"""
        return """{"providers":[$provider],"providerDrafts":[$draft],"customAgents":[{"id":"c","name":"Coder","command":"coder --fast"}]}"""
    }

    private fun cleanedSettings(): Pair<String, AppSettings> {
        val file = File(tmp.newFolder(), "settings.json").apply { writeText(settingsJson()) }
        val item = SettingsCopy.clean(BackupArchive.Item(BackupArchive.SETTINGS_ENTRY, file, file.length()), BackupCleaning.create(emptyList(), tmp.newFolder()))
        val text = item.file!!.readText()
        return text to Json { ignoreUnknownKeys = true }.decodeFromString(AppSettings.serializer(), text)
    }

    @Test
    fun `a provider draft's name, address, header values and chat title are cleaned, and a gateway's account id stays`() {
        val (text, settings) = cleanedSettings()
        assertFalse(plainKey in text || "hunter22pw" in text || "sk-proj-" in text || "b".repeat(24) in text || "c".repeat(24) in text, text)
        val draft = settings.providerDrafts.single()
        assertEquals("acme", draft.headers["X-Org"])
        assertEquals("\"acme\"", draft.fields["user"])
        assertEquals(listOf("m1"), draft.models)
        assertTrue("0123456789abcdef0123456789abcdef/gw/openai" in settings.providers.single().baseUrl, settings.providers.single().baseUrl)
    }

    /** Every string field of [serializer]'s class, nested classes included, as dotted paths. */
    private fun strings(d: SerialDescriptor, prefix: String = ""): Set<String> = (0 until d.elementsCount).flatMap { i ->
        val e = d.getElementDescriptor(i)
        val name = prefix + d.getElementName(i)
        when {
            e.kind == PrimitiveKind.STRING -> listOf(name)
            e.kind == StructureKind.LIST && e.getElementDescriptor(0).kind == PrimitiveKind.STRING -> listOf(name)
            e.kind == StructureKind.MAP -> listOf(name)
            e.kind == StructureKind.CLASS -> strings(e, "$name.").toList()
            else -> emptyList()
        }
    }.toSet()

    @Test
    fun `every string field of providers, drafts and custom agents is cleaned or kept on purpose`() {
        val classes: Map<String, KSerializer<*>> = mapOf("providers" to ProviderConfig.serializer(), "providerDrafts" to ProviderDraft.serializer(), "customAgents" to CustomAgent.serializer())
        classes.forEach { (list, serializer) ->
            val decided = SettingsCopy.CLEANED.getValue(list) + SettingsCopy.KEPT.getValue(list)
            assertEquals(strings(serializer.descriptor), decided, list)
        }
    }

    @Test
    fun `a number is a vault value only whole, and in Locus's own JSON numbers are never touched`() {
        val t = BackupText(listOf("482913"))
        val own = """{"savedAt":1714829130000,"pin":482913}"""
        assertSame(own, t.own(own))
        assertEquals("""{"savedAt":1714829130000}""", t.text("""{"savedAt":1714829130000}"""))
        assertEquals("""{"n":"[secret]"}""", t.text("""{"n":482913}"""))
        assertFalse(RawPayloads.holds("""[{"type":"text","text":"x","at":1714829130000}]""", t))
        assertTrue(RawPayloads.holds("""[{"type":"text","text":"x","n":482913}]""", t))
    }

    private fun nested(levels: Int, inner: String) = "{\"a\":" + "[".repeat(levels) + inner + "]".repeat(levels) + "}"

    @Test
    fun `JSON 5,000 and 100,000 levels deep goes through the whole cleaner, read as text`() {
        val key = "sk-" + "Deep5a8F3k2M9x1Lq7Wz4Rt6"
        for (levels in listOf(5_000, 100_000)) {
            val f = ChatsFixture(File(tmp.newFolder(), "locus.db"))
            val deep = nested(levels, "\"token $key\"")
            f.chat("x")
            f.message("x", "USER", f.parts(Part.Text("go")), search = "go")
            f.message(
                "x", "ASSISTANT", f.parts(Part.ToolCall("call_x", "run_command", deep)), "ANTHROPIC_MESSAGES",
                """[{"type":"thinking","thinking":"t","signature":"s"},{"type":"tool_use","id":"call_x","name":"run_command","input":$deep}]""",
            )
            f.message("x", "TOOL", f.parts(Part.ToolResult("call_x", "run_command", deep)))
            f.message("x", "ASSISTANT", f.parts(Part.Text("ok")), "OPENAI_CHAT", """{"reasoning_replay":{"source":"s","text":"t","x":$deep}}""")
            f.audit("x", "call_x", "run_command", deep, deep)
            f.close()
            val snapshot = File(tmp.newFolder(), DatabaseBackup.NAME)
            DatabaseBackup.snapshotFile(f.file, snapshot)
            val out = SnapshotCleaner(emptyList()).clean(snapshot).file
            val text = out.readBytes().decodeToString()
            assertFalse(key in text, "$levels levels")
            val c = androidx.sqlite.driver.bundled.BundledSQLiteDriver().open(out.path)
            val parts = c.prepare("SELECT partsJson FROM messages ORDER BY seq").use { s -> buildList { while (s.step()) add(s.getText(0)) } }
            c.close()
            val call = ConversationRepository.json.decodeFromString(ConversationRepository.partsSerializer, parts[1]).single() as Part.ToolCall
            assertEquals(BackupJson.REMOVED_ARGUMENTS, call.argumentsJson)
        }
    }

    @Test
    fun `a link's long ids stay, its secret query value goes, and a change only in extras or reasoning keeps later thinking`() {
        val t = BackupText(emptyList())
        val sha = "0123456789abcdef0123456789abcdef01234567"
        assertEquals("https://github.com/o/r/blob/$sha/README.md?code=[secret]", t.scrub("https://github.com/o/r/blob/$sha/README.md?code=abc12345"))
        val f = ChatsFixture(File(tmp.newFolder(), "locus.db"))
        f.chat("y")
        f.message("y", "USER", f.parts(Part.Text("look")), search = "look")
        f.message("y", "TOOL", f.parts(Part.ToolResult("c1", "fetch", "page", extras = listOf(ToolExtra.Link("https://x.example/cb?code=abc12345", "Open")))))
        f.message("y", "ASSISTANT", f.parts(Part.Reasoning("thinking about sk-" + "Rsn6a8F3k2M9x1Lq7Wz4Rt6"), Part.Text("Seen.")), "OPENAI_RESPONSES", null, "Seen.")
        val thinking = """[{"type":"thinking","thinking":"t","signature":"s"},{"type":"text","text":"Done."}]"""
        f.message("y", "ASSISTANT", f.parts(Part.Text("Done.")), "ANTHROPIC_MESSAGES", thinking, "Done.")
        f.close()
        val snapshot = File(tmp.newFolder(), DatabaseBackup.NAME)
        DatabaseBackup.snapshotFile(f.file, snapshot)
        val out = SnapshotCleaner(emptyList()).clean(snapshot).file
        val c = androidx.sqlite.driver.bundled.BundledSQLiteDriver().open(out.path)
        val raws = c.prepare("SELECT rawPayload FROM messages ORDER BY seq").use { s -> buildList { while (s.step()) add(if (s.isNull(0)) null else s.getText(0)) } }
        val text = c.prepare("SELECT group_concat(partsJson) FROM messages").use { it.step(); it.getText(0) }
        c.close()
        assertEquals(thinking, raws.last())
        assertFalse("abc12345" in text || "Rsn6a8F3k2" in text, text)
    }

    @Test
    fun `passwords in addresses and secret query values go from free text, as on the Activity screen`() {
        val t = BackupText(emptyList())
        val out = t.text("connecting to postgres://admin:S3cr3tPw@db/x and https://h.example/a?sig=Zq81nmA9 done")
        assertFalse("S3cr3tPw" in out || "Zq81nmA9" in out, out)
        assertTrue(RawPayloads.holds("""[{"type":"text","text":"postgres://admin:S3cr3tPw@db/x"}]""", t))
        // Escaped slashes, as some JSON writers put them, are looked at too.
        val escaped = t.arguments("""{"url":"https:\/\/admin:hunter22@db.example.com"}""")
        assertFalse("hunter22" in escaped, escaped)
    }

    @Test
    fun `a connector whose parser dropped a repeated member never goes in as written`() {
        val connector = """{"id":"s","kind":"mcp","name":"S","description":"d","baseUrl":"https://h/mcp?api_key=$plainKey","baseUrl":"https://h/mcp"}"""
        val out = ConnectorProposals.clean(connector, BackupText(emptyList()))
        assertFalse(plainKey in out, out)
        assertEquals("s", ((Json.parseToJsonElement(out) as JsonObject)["id"] as JsonPrimitive).content)
        assertTrue(JsonScan.duplicates("""{"a":1,"b":{"a":2},"a":3}"""))
        assertFalse(JsonScan.duplicates("""{"a":1,"b":[{"a":2},{"a":3}],"c":"\"a\":"}"""))
        assertTrue(JsonScan.tooDeep(nested(101, "1")))
        assertFalse(JsonScan.tooDeep(nested(50, "\"[[[[\"")))
    }
}
