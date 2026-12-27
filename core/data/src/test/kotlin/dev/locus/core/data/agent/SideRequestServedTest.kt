package dev.locus.core.data.agent

import dev.locus.core.agent.TextAction
import dev.locus.core.data.repository.AnalyticsPeriod
import dev.locus.core.data.repository.AnalyticsRepository
import dev.locus.core.data.repository.CostEstimate
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.UsageSource
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Requests beside the chat's own steps are counted as the model that answered them (docs/design/cost.md, "The model that answered"). */
class SideRequestServedTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )
    private val prices = mapOf("test-model" to ModelPrice(1.0, 10.0), "dear-model" to ModelPrice(10.0, 100.0))

    /** A reply of 100k tokens in and 10k out ($2.00 on "dear-model", $0.20 on "test-model") that says "dear-model" wrote it. */
    private val reply = """data: {"model":"dear-model","choices":[{"delta":{"content":"June."},"finish_reason":"stop"}]}""" + "\n\n" +
        """data: {"model":"dear-model","choices":[],"usage":{"prompt_tokens":100000,"completion_tokens":10000}}""" + "\n\ndata: [DONE]\n\n"

    private fun TestScope.graph() =
        TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler)).apply { script(reply) }

    private suspend fun TestGraph.chat(): String {
        val chat = conversations.create(ScriptedProvider.config.id).id
        val now = System.currentTimeMillis()
        listOf(Role.USER to "chart it", Role.ASSISTANT to "Done.", Role.USER to "and May?", Role.ASSISTANT to "Sales rose.")
            .forEachIndexed { i, (role, text) -> conversations.append(Message("m$i", chat, role, listOf(Part.Text(text)), now + i)) }
        return chat
    }

    /** The one request stored is [source]'s, by the model that answered, and Insights counts it at that model's price. */
    private fun TestGraph.assertCounted(source: UsageSource) {
        val event = database.usageEventRows.single()
        assertEquals(source.wire, event.source)
        assertEquals("dear-model", event.model)
        val now = event.createdAt + 1
        val cost = AnalyticsRepository.buildReport(
            AnalyticsPeriod.Week, now - 86_400_000L, now, emptyList(), emptyList(), emptyList(), settings, emptyList(), ZoneOffset.UTC,
            eventRows = listOf(event), price = { _, model, _ -> prices[model] }, pricesOn = true,
        ).cost
        assertEquals(CostEstimate(2.0, priced = 1), cost.period)
    }

    @Test
    fun `a helper job`() = runTest {
        val g = graph()
        assertEquals("June.", g.helper.complete(ScriptedProvider.config, "Which month?", source = UsageSource.TITLE))
        g.assertCounted(UsageSource.TITLE)
    }

    @Test
    fun `a text action`() = runTest {
        val g = graph()
        val done = TextActionRunner(g.settingsRepository, g.access, g.onDevice, g.usage).run(TextAction.entries.first(), "Sales rose.", null)
        assertEquals("dear-model", assertIs<TextActionOutcome.Done>(done).model)
        g.assertCounted(UsageSource.TEXT_ACTION)
    }

    @Test
    fun `a side question`() = runTest {
        val g = graph()
        val chat = g.chat()
        g.sideQuestions.ask(chat, "which month was best?")
        g.sideQuestions.threads.first { it[chat]?.current?.done == true }
        g.assertCounted(UsageSource.SIDE_QUESTION)
    }

    @Test
    fun `a summary asked for by hand`() = runTest {
        val g = graph()
        val chat = g.chat()
        g.runner.compactNow(chat)
        g.runner.states.first { it[chat]?.running == false && g.database.usageEventRows.isNotEmpty() }
        g.assertCounted(UsageSource.COMPACTION)
    }
}
