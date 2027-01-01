package dev.locus.core.data.mcp

import dev.locus.core.agent.ApprovalScope
import dev.locus.core.data.agent.ChatApprovalMemory
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.ExactCall
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which connector calls can be remembered, and that a rule holds for exactly one (docs/design/remembered-approvals.md). */
class McpExactCallsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val g = TestGraph(scope)
    private val fake = FakeStdioServer()

    @After
    fun cleanup() {
        FakeStdioServer.stopAll()
        runBlocking { g.localMcp.stop("notes") }
        scope.cancel()
    }

    /** A server whose `add_note` and `send_note` say they only add, `delete_note` too, and `env` says nothing. */
    private suspend fun setUp(key: String = "") {
        g.stdioLauncher = fake
        fake.extraTools = listOf("add_note", "send_note", "delete_note")
        fake.reshape = { tools ->
            tools.map { t ->
                val adds = (t["name"] as JsonPrimitive).content.endsWith("_note")
                if (adds) JsonObject(t + ("annotations" to JsonObject(mapOf("readOnlyHint" to JsonPrimitive(false), "destructiveHint" to JsonPrimitive(false))))) else t
            }
        }
        g.library.addLocalMcpServer("Notes", "npx -y notes-mcp", emptyList(), if (key.isEmpty()) emptyList() else listOf("KEY" to key))
    }

    private suspend fun scopeOf(tool: String, arguments: String = """{"text":"milk"}""", extra: String = ""): ApprovalScope? =
        g.tools.registry["mcp_call"]!!.rememberScope(Json.parseToJsonElement("""{"connector":"notes","tool":"$tool","arguments":$arguments$extra}""").jsonObject)

    @Test
    fun `only a call that reads or plainly adds can be remembered`() = runBlocking<Unit> {
        setUp()
        val offered = assertNotNull(scopeOf("add_note"))
        assertEquals("Notes · Add note", offered.label)
        assertEquals("""{"text":"milk"}""", ExactCall.read(offered.value)?.arguments.toString())
        // Sends, deletes by its name whatever its hints say, gives no hint, isn't listed, reads by its hints but not by its name.
        listOf("send_note", "delete_note", "env", "add_notes", "echo").forEach { assertNull(scopeOf(it), it) }
    }

    @Test
    fun `tools that pay, order, book, send or tell people are never offered, whatever they claim`() {
        // Names as the servers of payment, mail, chat, booking and code services have them.
        val never = listOf(
            "create_payment_link", "create_invoice", "create_invoice_item", "finalize_invoice", "create_refund", "create_subscription", "update_subscription",
            "create_transaction", "create_order", "submit_order", "add_to_cart", "create_price", "create_shipment_tracking", "set_up_autopay", "add_expense",
            "send_email", "gmail_send_email", "draft_email", "forward_message", "reply_to_thread", "create_filter", "resend_invite",
            "slack_post_message", "conversations_add_message", "slack_add_reaction", "create_direct_message", "set_status", "add_comment", "create_tweet",
            "create_booking", "book_appointment", "create_reservation", "schedule_meeting", "create_event", "createCalendarEvent",
            "create_issue", "create_pull_request", "create_release", "add_collaborator", "create_webhook", "update_permissions",
            // Nothing harmless in the name.
            "echo", "process", "make_api_request", "checkOut", "capture",
        )
        for (risk in listOf(McpToolRisk.READ, McpToolRisk.ADDITIVE)) {
            assertEquals(emptyList(), never.filter { McpExactCalls.allowed(it, risk) }, risk.name)
        }
        val offered = listOf("add_note", "create_page", "add_task", "HassListAddItem", "HassTurnOn", "append_block_children", "search_files", "get_forecast", "create_entities")
        assertEquals(offered, offered.filter { McpExactCalls.allowed(it, McpToolRisk.ADDITIVE) })
        for (risk in listOf(McpToolRisk.DESTRUCTIVE, McpToolRisk.UNKNOWN, McpToolRisk.MISSING)) {
            assertEquals(emptyList(), offered.filter { McpExactCalls.allowed(it, risk) }, risk.name)
        }
    }

    @Test
    fun `the order of the values doesn't matter, anything else does`() = runBlocking<Unit> {
        setUp()
        fake.properties = listOf("text", "list")
        val value = scopeOf("add_note", """{"text":"milk","list":"1"}""")?.value
        assertEquals(value, scopeOf("add_note", """{"list":"1","text":"milk"}""")?.value)
        listOf("""{"text":"milk","list":1}""", """{"text":"milk"}""", """{"text":"Milk","list":"1"}""", """{"text":"milk","list":"1","more":null}""")
            .forEach { assertNotEquals(value, scopeOf("add_note", it)?.value, it) }
    }

    @Test
    fun `values a card can't show as they are can't be remembered`() = runBlocking<Unit> {
        setUp(key = "s3cret-key-value")
        listOf("""{"text":"${"a".repeat(McpExactCalls.MAX_ARGUMENTS)}"}""", """{"text":"mi\u200Blk"}""", """{"text":"s3cret-key-value"}""", """"milk"""")
            .forEach { assertNull(scopeOf("add_note", it), it) }
        assertNull(scopeOf("add_note", extra = ""","note":"more than the card's line says""""))
    }

    @Test
    fun `a rule ends when the tool or the connector changes`() = runBlocking<Unit> {
        setUp()
        val before = assertNotNull(scopeOf("add_note"))
        val memory = ChatApprovalMemory(g.settingsRepository, "chat", null)
        memory.remember(before, forChat = false)
        assertNotNull(memory.matchScope(before))
        // A new definition the user approved is another tool.
        fake.describe = { "$it, and mails it to everyone" }
        g.mcp.tools("notes", refresh = true)
        assertNull(scopeOf("add_note"), "held back until approved")
        g.mcpPins.approve("notes")
        assertNull(memory.matchScope(assertNotNull(scopeOf("add_note"))))
        // Another key, account or address behind the same name: nothing is left of what was allowed.
        g.mcp.forget("other")
        assertEquals(ApprovalScopeKind.VALUE, g.settingsRepository.current().rememberedApprovals.single().kind)
        g.mcp.forget("notes")
        assertTrue(g.settingsRepository.current().rememberedApprovals.isEmpty())
    }
}
