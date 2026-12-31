package dev.locus.core.data.agent

import dev.locus.core.agent.ApprovalFlag
import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.CallMachine
import dev.locus.core.agent.CallPlace
import dev.locus.core.agent.FileDiff
import dev.locus.core.agent.ParkedStep
import dev.locus.core.agent.ProposalDraft
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.answerableOutside
import dev.locus.core.agent.argumentsOf
import dev.locus.core.agent.cardContent
import dev.locus.core.data.needsyou.Proposal
import dev.locus.core.data.needsyou.ProposalOrigin
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** An approval kept for later (a parked card, a scheduled run's proposal) asks with every word it had. */
class StoredApprovalWholeTest {
    @get:Rule val tmp = TemporaryFolder()

    private val why = "This sends an email. " + "It names everyone it goes to. ".repeat(60)
    private val message = "Hi Bo,\n\n" + "a long line of the message. ".repeat(200) + "THE END"
    private val rows = listOf(ApprovalPreview.Row("To", "bo@x.dev", outward = true), ApprovalPreview.Row("Message", message))

    private fun request(preview: ApprovalPreview?, arguments: String = "{}") =
        ApprovalRequest("c", "t", "email_send", ToolRisk.NETWORK, "Send “Keys”\n$why", arguments, flags = setOf(ApprovalFlag.MUST_CONFIRM), preview = preview, why = why)

    /** What [tool] is asked with, in a plain chat. */
    private suspend fun asked(words: String, arguments: String, line: ApprovalLineText? = null, own: ApprovalPreview? = null): ApprovalRequest {
        val tool = object : Tool {
            override val risk = ToolRisk.WRITE
            override val spec = ToolSpec("t", "T.", JsonObject(emptyMap()))
            override fun describe(args: JsonObject) = words
            override suspend fun preview(args: JsonObject) = own
            override suspend fun execute(args: JsonObject) = ToolResult("ok")
        }
        val content = tool.cardContent(argumentsOf(arguments)!!, line)
        return ApprovalRequest("c", "t", "t", ToolRisk.WRITE, words, arguments, flags = emptySet(), preview = content.preview, summaryText = line, lineSaysAll = content.lineSaysAll)
    }

    private fun parked(request: ApprovalRequest): ApprovalRequest {
        ParkedRuns(tmp.root).park(ParkedStep("a", request, emptyList()))
        // As a new process reads it.
        return ParkedRuns(tmp.root).load().single().request()
    }

    @Test
    fun `a parked card keeps its reason and its message`() {
        val back = parked(request(ApprovalPreview(rows)))
        assertEquals(why, back.why)
        assertEquals(rows.map { it.value to it.outward }, back.preview?.rows?.map { it.value to it.outward })
    }

    @Test
    fun `a parked card still says where it runs, and claims no place it doesn't know`() {
        listOf(null, CallPlace("app", CallMachine.Phone), CallPlace(null, CallMachine.Remote("h", "pi", "/srv/app")), CallPlace("app", null)).forEach { place ->
            assertEquals(place, parked(request(null).copy(place = place)).place)
        }
    }

    @Test
    fun `a parked file change, whose diff isn't kept, has its arguments and can't be allowed outside Locus`() = runTest {
        val change = ApprovalPreview(emptyList(), diff = FileDiff("a.txt", FileDiff.State.CHANGE, listOf("+all of it")), says = setOf("content"))
        val write = asked("Edit a.txt", """{"path":"a.txt","content":"all of it"}""", own = change)
        assertFalse(write.answerableOutside)
        val back = parked(write)
        assertFalse(back.answerableOutside)
        assertEquals(listOf("content" to "all of it"), back.preview?.allRows?.map { it.label to it.value })
    }

    @Test
    fun `a parked tap can be allowed outside only when its line named the button`() = runTest {
        val tap = """{"ref":"e41"}"""
        val named = ApprovalLineText(ApprovalPhrase.BROWSER_TAP_NAMED, "Reserve", "booking.example")
        assertTrue(parked(asked(named.english, tap, named)).answerableOutside)
        val unnamed = ApprovalLineText(ApprovalPhrase.BROWSER_TAP, "booking.example")
        assertFalse(parked(asked(unnamed.english, tap, unnamed)).answerableOutside)
        assertFalse(parked(asked("Shop · Buy", """{"tool":"buy","arguments":{"ref":"e2"}}""")).answerableOutside)
    }

    @Test
    fun `a card parked by an older version is answered in Locus`() {
        val old = Json.decodeFromString<ParkedRecord>("""{"chatId":"c","assistantId":"a","since":1,"expiresAt":2,"callId":"t","toolName":"browser_click","risk":"WRITE","summary":"Click e41","argumentsJson":"{\"ref\":\"e41\"}","flags":[]}""")
        assertFalse(old.request().answerableOutside)
    }

    @Test
    fun `a card or proposal kept without rows lists what its line doesn't say`() {
        val arguments = """{\"to\":\"bo@x.dev\",\"body\":\"Hi Bo\",\"value\":\"sk-4711\"}"""
        val old = Json.decodeFromString<ParkedRecord>("""{"chatId":"c","assistantId":"a","since":1,"expiresAt":2,"callId":"t","toolName":"x","risk":"WRITE","summary":"Send to bo@x.dev\nIt names Hi Bo.","argumentsJson":"$arguments","flags":[]}""")
        val draft = ProposalDraft("c", "t", "x", arguments.replace("\\", ""), "Send to bo@x.dev", why, emptySet(), emptySet(), null)
        for (request in listOf(old.request(), Proposal.of(Proposal.entity("p", draft, ProposalOrigin("task", "Inbox"), 1, 2)).request())) {
            assertEquals(listOf("body" to "Hi Bo", "value" to ApprovalPhrase.ROW_VALUE_NOT_SHOWN.english), request.preview?.allRows?.map { it.label to it.value })
            assertFalse(request.answerableOutside)
        }
    }

    @Test
    fun `a proposal keeps its reason and its message`() {
        val draft = ProposalDraft("c", "t", "email_send", "{}", "Send “Keys”", why, setOf(ApprovalFlag.MUST_CONFIRM), emptySet(), ApprovalPreview(rows))
        val back = Proposal.of(Proposal.entity("p", draft, ProposalOrigin("task", "Inbox"), 1, 2)).request()
        assertEquals(why, back.why)
        assertEquals("Send “Keys”\n$why", back.summary)
        assertEquals(message, back.preview?.rows?.last()?.value)
    }
}
