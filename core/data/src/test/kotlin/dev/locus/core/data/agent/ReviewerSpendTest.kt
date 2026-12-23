package dev.locus.core.data.agent

import dev.locus.core.agent.Billed
import dev.locus.core.agent.ReviewContext
import dev.locus.core.agent.ReviewerUnavailable
import dev.locus.core.agent.Verdict
import dev.locus.core.llm.LlmException
import dev.locus.core.model.AppSettings
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.UsageSource
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the safety reviewer reports to the task's budget and to Insights (#858): each request it was billed for, once,
 * with or without a verdict, and an estimate marked as one.
 */
class ReviewerSpendTest {
    private val cloud = ScriptedProvider.config
    private val settings = AppSettings(providers = listOf(cloud), defaultProviderId = cloud.id)
    private val verdict = """{\"verdict\":\"allow\",\"reason\":\"you asked\"}"""
    private val spent = mutableListOf<Pair<String?, Billed>>()
    private val ctx = ReviewContext(listOf("tidy my notes"), null, "write_file", ToolRisk.WRITE, "Write notes.md", null, "{}", spent = { id, b -> spent += id to b })

    private suspend fun TestGraph.logged(): List<TokenUsage?> = database.usageEventDao.observeSince(0).first().filter { it.source == UsageSource.REVIEWER.wire }
        .map { e -> e.usageJson?.let { Json.decodeFromString(TokenUsage.serializer(), it) } }

    private suspend fun TestGraph.review() = assertNotNull(reviewer.reviewerFor(cloud, null)).review(ctx)

    @Test
    fun `a verdict's request is counted once in both, with the provider's figures`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.script(ScriptedProvider.text("""{"verdict":"allow","reason":"you asked"}""", 1_200, 25))
        assertEquals(Verdict.ALLOW, g.review()?.verdict)
        assertEquals(listOf<Pair<String?, Billed>>(cloud.id to Billed(TokenUsage(1_200, 25), cloud.model)), spent)
        assertEquals(listOf<TokenUsage?>(TokenUsage(1_200, 25)), g.logged())
    }

    @Test
    fun `a reply that isn't a verdict was billed all the same`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.script(ScriptedProvider.text("Sure!", 1_200, 5))
        assertFailsWith<ReviewerUnavailable> { g.review() }
        assertEquals(listOf(TokenUsage(1_200, 5)), spent.map { it.second.usage })
        assertEquals(listOf<TokenUsage?>(TokenUsage(1_200, 5)), g.logged())
    }

    @Test
    fun `a review that failed after the provider billed it is counted once`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.script(
            "data: {\"choices\":[{\"delta\":{\"content\":\"{\"},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":1200,\"completion_tokens\":7}}\n\n" +
                "data: {\"error\":{\"message\":\"The server had an error\",\"code\":503}}\n\n",
        )
        assertFailsWith<LlmException> { g.review() }
        assertEquals(listOf(Billed(TokenUsage(1_200, 7), cloud.model)), spent.map { it.second })
        assertEquals(listOf<TokenUsage?>(TokenUsage(1_200, 7)), g.logged())
    }

    @Test
    fun `a review out of time is counted from a marked estimate`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.http = { awaitCancellation() }
        assertNull(withTimeoutOrNull(8_000) { g.review() })
        val bill = spent.single().second
        assertNull(bill.reported, "wholly estimated")
        assertTrue(bill.usage.input > 0)
        assertEquals(listOf<TokenUsage?>(bill.usage.copy(estimated = bill.usage.context)), g.logged())
    }

    @Test
    fun `a verdict without usage is estimated for the budget only`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.script("data: {\"choices\":[{\"delta\":{\"content\":\"$verdict\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
        assertEquals(Verdict.ALLOW, g.review()?.verdict)
        assertNull(spent.single().second.reported)
        assertTrue(spent.single().second.usage.input > 0)
        assertEquals(listOf<TokenUsage?>(null), g.logged())
    }

    @Test
    fun `a review the provider refused outright costs nothing`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.http = { respond("""{"error":{"message":"slow down"}}""", io.ktor.http.HttpStatusCode.TooManyRequests) }
        assertFailsWith<LlmException> { g.review() }
        assertTrue(spent.isEmpty(), "$spent")
        assertTrue(g.logged().isEmpty())
    }
}
