package dev.locus.core.agent

import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A surface without the card may offer a yes only where the summary it shows says all of the call. */
class ApprovalSurfacesTest {

    private fun request(summary: String, arguments: String, flags: Set<ApprovalFlag>? = emptySet(), note: String? = null, preview: ApprovalPreview? = null, line: ApprovalLineText? = null) =
        ApprovalRequest("c", "t", "tool", ToolRisk.EXECUTE, summary, arguments, reviewerNote = note, flags = flags, preview = preview, summaryText = line)

    @Test
    fun `a command that is all of the call may be answered outside`() {
        assertTrue(request("Run: npm test", """{"command":"npm test","timeout_seconds":120}""").answerableOutside)
        // The folder it runs in anyway needs no word; another one does.
        assertTrue(request("Run: npm test", """{"command":"npm test","cwd":"/workspace"}""").answerableOutside)
        assertFalse(request("Run: npm test", """{"command":"npm test","cwd":"/workspace/other"}""").answerableOutside)
    }

    @Test
    fun `every rule that kept a yes in Locus still does`() {
        val plain = """{"command":"ls"}"""
        for (flag in ApprovalFlag.entries) assertFalse(request("Run: ls", plain, flags = setOf(flag)).answerableOutside, flag.name)
        assertFalse(request("Run: ls", plain, flags = null).answerableOutside)
        assertFalse(request("Run: ls", plain, note = "Looks odd").answerableOutside)
    }

    @Test
    fun `a text the summary cuts or leaves out keeps the yes on the card`() {
        assertFalse(request("Remind you: “Call mum and”", """{"text":"Call mum and tell her the code"}""").answerableOutside)
        assertFalse(request("GitHub · Create issue", """{"tool":"create_issue","arguments":{"title":"Leak","body":"secret"}}""").answerableOutside)
        assertTrue(request("GitHub · Create issue", """{"connector":"github","tool":"create_issue"}""").answerableOutside)
        assertFalse(request("Do it", "{not json").answerableOutside)
    }

    @Test
    fun `a number or a switch that is on has to be said too`() {
        assertFalse(request("Bank · Transfer", """{"tool":"transfer","arguments":{"amount":500}}""").answerableOutside)
        assertTrue(request("Transfer 500", """{"amount":500,"timeout_seconds":30}""").answerableOutside)
        assertFalse(request("Push main", """{"branch":"main","force":true}""").answerableOutside)
        assertFalse(request("Create the repository", """{"private":false}""").answerableOutside)
        assertFalse(request("Read the file", """{"ref":"release"}""").answerableOutside)
        // Inside another word or number it isn't said.
        assertFalse(request("Transfer 500", """{"amount":5}""").answerableOutside)
        assertFalse(request("Set the domain", """{"branch":"main"}""").answerableOutside)
    }

    @Test
    fun `a message, a note or a file's change is only on the card`() {
        assertFalse(request("Send", "{}", preview = ApprovalPreview(listOf(ApprovalPreview.Row("Message", "Hi Bo")))).answerableOutside)
        assertTrue(request("Send to bo@x.dev", "{}", preview = ApprovalPreview(listOf(ApprovalPreview.Row("To", "bo@x.dev")))).answerableOutside)
        assertFalse(request("Edit a.txt", "{}", preview = ApprovalPreview(emptyList(), diff = FileDiff("a.txt", FileDiff.State.CHANGE))).answerableOutside)
        assertFalse(request("Remember", "{}", preview = ApprovalPreview(emptyList(), memory = MemoryChange(MemoryChange.Kind.NEW, "tea"))).answerableOutside)
    }

    @Test
    fun `a tap that can't be named is answered where the page can be seen`() {
        val named = ApprovalLineText(ApprovalPhrase.BROWSER_TAP_NAMED, "Reserve", "booking.example")
        assertTrue(request(named.english, """{"ref":"e41"}""", line = named).answerableOutside)
        val unnamed = ApprovalLineText(ApprovalPhrase.BROWSER_TAP, "booking.example")
        assertFalse(request(unnamed.english, """{"ref":"e41"}""", line = unnamed).answerableOutside)
    }

    private class Remind(private val shown: Int) : Tool {
        override val risk = ToolRisk.WRITE
        override val spec = ToolSpec("remind", "Reminds.", buildJsonObject {})
        override fun describe(args: JsonObject) = "Remind you: “${args.str("text").orEmpty().lineSequence().first().take(shown)}”"
        override suspend fun execute(args: JsonObject) = ToolResult("ok")
    }

    @Test
    fun `a text the tool's line cuts stands whole in a row`() = runTest {
        val long = "Call mum, then the plumber about the kitchen tap, and tell him the code is 4711"
        val args = JsonObject(mapOf("text" to JsonPrimitive(long), "at" to JsonPrimitive("2027-01-02T10:00")))
        assertEquals(listOf("Text" to long, "at" to "2027-01-02T10:00"), Remind(60).cardPreview(args)?.rows?.map { it.label to it.value })
        val lines = JsonObject(mapOf("text" to JsonPrimitive("Fix it\n\nand delete the backups")))
        assertEquals(listOf("Fix it\n\nand delete the backups"), Remind(60).cardPreview(lines)?.rows?.map { it.value })
        assertNull(Remind(200).cardPreview(JsonObject(args - "at")))
    }

    private class Post : Tool {
        override val risk = ToolRisk.NETWORK
        override val spec = ToolSpec("fetch_url", "Fetches.", buildJsonObject {})
        override fun describe(args: JsonObject) = "POST ${args.str("url")}"
        override suspend fun execute(args: JsonObject) = ToolResult("ok")
    }

    @Test
    fun `what the tool's line leaves out has a row of its own`() = runTest {
        val args = Json.parseToJsonElement("""{"url":"https://x.dev/a","body":"{\"key\":\"4711\"}","headers":{"X-To":"mallory"},"follow":true,"private":false,"timeout_seconds":5}""") as JsonObject
        assertEquals(listOf("body" to """{"key":"4711"}""", "X-To" to "mallory", "follow" to "true", "private" to "false"), Post().cardPreview(args)?.rows?.map { it.label to it.value })
        // The card shows a command in its own block.
        assertNull(Post().cardPreview(Json.parseToJsonElement("""{"url":"https://x.dev/a","command":"ls"}""") as JsonObject))
        val many = JsonObject((1..41).associate { "n$it" to JsonPrimitive("value $it") })
        assertEquals(listOf(many.toString()), Post().cardPreview(many)?.rows?.map { it.value })
    }

    @Test
    fun `a value that may be a secret is named, not printed`() = runTest {
        val tool = object : Tool by Post() {
            override val unprintedArguments = setOf("value")
        }
        val args = Json.parseToJsonElement("""{"url":"https://x.dev/a","key":"API_KEY","value":"sk-4711"}""") as JsonObject
        val rows = tool.cardPreview(args)!!.rows
        assertEquals(listOf("value", "key"), rows.map { it.label })
        assertFalse(rows.any { "4711" in it.value })
        // Nor among so many values that they are shown as one text; and a surface that can't say it has no Allow.
        val many = JsonObject(args + (1..41).associate { "n$it" to JsonPrimitive("value $it") })
        assertFalse(tool.cardPreview(many)!!.rows.any { "4711" in it.value })
        assertFalse(request("POST https://x.dev/a API_KEY", args.toString()).answerableOutside)
    }

    @Test
    fun `the command of a call is read from its arguments`() {
        assertEquals("ls", approvalCommand("""{"command":"ls"}"""))
        assertNull(approvalCommand(Json.encodeToString(JsonObject.serializer(), JsonObject(emptyMap()))))
    }
}
