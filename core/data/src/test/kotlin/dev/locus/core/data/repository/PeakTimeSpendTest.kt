package dev.locus.core.data.repository

import dev.locus.core.agent.SentView
import dev.locus.core.data.agent.sentCost
import dev.locus.core.database.MessageStatRow
import dev.locus.core.database.TaskRunEntity
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReplyInfo
import dev.locus.core.model.Role
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.UsageSource
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * DeepSeek's peak prices (docs/design/cost.md, "Peak hours") where stored requests are priced later: Insights, "What was
 * sent", a task's receipt and a helper's row. A million input tokens cost $0.15, and $0.30 from 06:00 to 10:00 UTC.
 */
class PeakTimeSpendTest {
    private val deepSeek = ProviderConfig("ds", "DeepSeek", ApiFormat.OPENAI_CHAT, "https://api.deepseek.com", "deepseek-flash")
    private val settings = AppSettings(providers = listOf(deepSeek), defaultProviderId = "ds", modelCatalog = true)
    private val catalogue = """{"deepseek":{"api":"https://api.deepseek.com","models":{"deepseek-flash":{"cost":{"input":0.15,"output":0.6}}}}}"""
    private val usage = TokenUsage(input = 1_000_000, output = 0)
    private val usageJson = """{"input":1000000,"output":0}"""
    private val reply = ReplyInfo("ds", "deepseek-flash")

    /** Tuesday 2026-12-15, at [time] UTC. */
    private fun at(time: String) = Instant.parse("2026-12-15T${time}Z").toEpochMilli()

    @Test
    fun `Insights prices each request at the time it was sent`() {
        fun row(time: String, totalMs: Long? = null) = MessageStatRow("c", "ASSISTANT", at(time), usageJson, providerId = "ds", model = "deepseek-flash", totalMs = totalMs)
        val rows = listOf(row("05:30:00"), row("06:00:05", totalMs = 10_000), row("07:00:00"), row("10:00:05", totalMs = 10_000), row("12:00:00"))
        val report = AnalyticsRepository.buildReport(
            AnalyticsPeriod.Week, at("00:00:00"), at("20:00:00"), rows, emptyList(), emptyList(), settings, emptyList(), ZoneOffset.UTC,
            price = priceLookup(settings, ModelCatalogIndex.parseModelsDev(catalogue)), pricesOn = true,
        )
        // Off-peak: 05:30, the one sent before 06:00, 12:00. Peak: 07:00, and the one sent before 10:00.
        assertEquals(3 * 0.15 + 2 * 0.30, report.cost.month.usd, 1e-9)
        assertEquals(report.cost.month.usd, report.cost.period.usd, 1e-9)
        assertEquals(0, report.cost.month.rough)
    }

    @Test
    fun `What was sent prices the request at its own time, not now`() {
        val index = ModelCatalogIndex.parseModelsDev(catalogue)
        fun cost(time: String) = (sentCost(settings, index, deepSeek, reply, usage, at(time)) as SentView.Cost.Known).usd
        assertEquals(listOf(0.15, 0.30, 0.15), listOf("05:59:59", "06:00:00", "10:00:00").map(::cost))
    }

    @Test
    fun `a receipt and a helper's row price stored requests at the time they were sent`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        g.http = { request -> if (request.url.host == "models.dev") respond(catalogue) else respond("", HttpStatusCode.NotFound) }
        g.directory.prepare()
        g.directory.catalog.first { it != null }

        val chat = g.conversations.create("ds").id
        val helper = g.conversations.createHelper("helper-1", chat, "call-1", "researcher", "Researcher #1", "ds", null, "You research.").id
        fun answer(id: String, chatId: String, time: String, totalMs: Long, vararg parts: Part) =
            Message(id, chatId, Role.ASSISTANT, parts.toList(), at(time), usage = usage, reply = reply.copy(totalMs = totalMs))
        g.database.taskRunDao.insert(TaskRunEntity("t", chat, at("05:00:00"), at("08:00:00"), TaskOutcome.DONE.wire))
        g.conversations.append(Message("u", chat, Role.USER, listOf(Part.Text("go")), at("05:00:00")))
        // Sent at 05:59:55 (off-peak), answered after 06:00.
        g.conversations.append(answer("a", chat, "06:00:05", 10_000, Part.ToolCall("call-1", "agent_spawn", "{}")))
        g.conversations.append(Message("hu", helper, Role.USER, listOf(Part.Text("look")), at("06:00:06")))
        g.conversations.append(answer("h1", helper, "06:00:07", 20_000, Part.Text("one")))
        g.conversations.append(answer("h2", helper, "07:00:00", 20_000, Part.Text("two")))
        // Sent at 05:59:58.
        g.usage.record(UsageSource.REVIEWER, chat, "ds", "deepseek-flash", usage, totalMs = 5_000, at = at("06:00:03"))

        val receipt = assertNotNull(g.receipts.latest(chat))
        assertEquals(4, receipt.tokens.requests)
        assertEquals(3 * 0.15 + 0.30, receipt.cost!!.usd, 1e-9)
        assertEquals(0.45, receipt.helperRuns.single().cost!!.usd, 1e-9)

        assertEquals(0.45, assertNotNull(g.subagents.helper(helper)).spend.usd, 1e-9)
        assertEquals(0.45, assertNotNull(g.subagents.observeByCall("call-1").first { it != null }).spend.usd, 1e-9)

        // The same turn on another branch of the chat goes through the replies' own query.
        val replies = g.receipts.inputs(chat).first().replies
        assertEquals(10_000L, replies.single().second.totalMs)
    }
}
