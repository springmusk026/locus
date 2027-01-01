package dev.locus.core.data.tasks

import dev.locus.core.agent.ChatPolicy
import dev.locus.core.agent.ReviewerClearance
import dev.locus.core.agent.RunScope
import dev.locus.core.agent.SkillScope
import dev.locus.core.agent.Taint
import dev.locus.core.agent.TaintSeed
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolDiscovery
import dev.locus.core.agent.ToolException
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.FollowUps
import dev.locus.core.model.ToolCapability
import dev.locus.core.testing.FakeFollowUpWork
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FollowUpToolTest {
    private val now = LocalDateTime.of(2026, 11, 10, 15, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
    private val plans = FollowUpPlans(null, FakeFollowUpWork(), { now }, { ZoneOffset.UTC })
    private val tool = FollowUpTool(plans, { _, _, _ -> emptySet() }, { ZoneOffset.UTC }, { now })

    private fun args(at: String = "2026-11-11T09:00", reason: String = "See if the parcel has arrived", check: String = "Look up the parcel.") = buildJsonObject {
        put("reason", reason)
        put("check", check)
        put("at", at)
    }

    private fun chat(depth: Int = 0, readOnly: Boolean = false, read: Set<String>? = null) =
        ToolCallContext("c", "call", depth, reviewer = null, run = RunScope(readOnly = readOnly, taint = read?.let { TaintSeed(it, emptySet()) }))

    @Test
    fun `it keeps what the chat had read from outside`() = runTest {
        withContext(chat(read = setOf("web_read", "mcp_call"))) { tool.execute(args()) }
        assertEquals(listOf("mcp_call", "web_read"), plans.now.list.single().outsideSources)
    }

    @Test
    fun `it sets one in its own chat and its result names it for the card`() = runTest {
        val result = withContext(chat()) { tool.execute(args()) }
        val set = plans.now.list.single()
        assertEquals("c", set.conversationId)
        assertEquals(set.id, FollowUps.call(args().toString(), result.content)?.id)
        assertEquals(LocalDateTime.of(2026, 11, 11, 9, 0).toInstant(ZoneOffset.UTC).toEpochMilli(), set.at)
    }

    @Test
    fun `a time in the quiet hours is moved, and the approval shows the time it will run`() = runTest {
        assertTrue("07:00" in tool.preview(args("2026-11-11T02:00"))!!.rows.single().value)
        val result = withContext(chat()) { tool.execute(args("2026-11-11T02:00")) }
        assertTrue("quiet hours" in result.content, result.content)
    }

    @Test
    fun `helpers, runs without the user and Read-only chats can't set one`() = runTest {
        assertFailsWith<ToolException> { tool.execute(args()) }
        assertFailsWith<ToolException> { withContext(chat(depth = 1)) { tool.execute(args()) } }
        assertFailsWith<ToolException> { withContext(chat(readOnly = true)) { tool.execute(args()) } }
        assertNotNull(withContext(chat(readOnly = true)) { tool.precheck(args()) })
        assertTrue(plans.now.list.isEmpty())
        // A Read-only run never gets that far either.
        assertEquals(ToolCapability.LOCAL, ToolCapability.of(FollowUps.TOOL))
    }

    @Test
    fun `it is refused before anyone is asked when it can't be set`() = runTest {
        withContext(chat()) {
            assertNull(tool.precheck(args()))
            assertNotNull(tool.precheck(args(reason = " ")))
            assertNotNull(tool.precheck(args(check = "")))
            assertNotNull(tool.precheck(args(reason = "x".repeat(FollowUps.MAX_REASON + 1))))
            assertNotNull(tool.precheck(args("2026-11-10T15:05")))
            tool.execute(args())
            assertNotNull(tool.precheck(args("2026-11-12T09:00")), "the chat has one")
        }
    }

    @Test
    fun `the first one always asks the user, later ones follow the tool's setting`() = runTest {
        assertEquals(ApprovalPhrase.REASON_FIRST_FOLLOW_UP, tool.mustConfirmText(args())?.phrase)
        assertEquals(ReviewerClearance.USER_ONLY, tool.reviewerClearance(args()))
        withContext(chat()) { tool.execute(args()) }
        assertNull(tool.mustConfirmText(args()))
        assertEquals(ReviewerClearance.REVIEWER, tool.reviewerClearance(args()))
    }

    @Test
    fun `a run that read outside content asks, and a temporary chat can't have one`() = runTest {
        assertEquals(ApprovalPhrase.REASON_TAINT_FOLLOW_UP, Taint.reasonText(tool, args(), setOf("web_read"), emptySet())?.phrase)
        assertNull(Taint.reasonText(tool, args(), emptySet(), emptySet()))
        assertNotNull(ChatPolicy.temporaryDenial(FollowUps.TOOL, temporary = true))
        assertNull(ChatPolicy.temporaryDenial(FollowUps.TOOL, temporary = false))
    }

    @Test
    fun `it is found by search only, and the tools listed up front stay the same`() {
        assertTrue(FollowUps.TOOL in ToolDiscovery.DISCOVERY_ONLY)
        assertEquals("library", SkillScope.groupOf(FollowUps.TOOL))
        val before = listOf("connector_create", "weather", "notify_me")
        assertEquals(ToolDiscovery.categories(before), ToolDiscovery.categories(before + FollowUps.TOOL))
    }
}
