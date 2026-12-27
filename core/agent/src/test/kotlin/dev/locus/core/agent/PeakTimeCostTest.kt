package dev.locus.core.agent

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.Part
import dev.locus.core.model.ReplyInfo
import dev.locus.core.model.Role
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskRecord
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.UsageSource
import org.junit.Test
import kotlin.test.assertEquals

/** A task over a change of price (docs/design/cost.md, "Peak hours"): each request at the price of when it was sent. */
class PeakTimeCostTest {
    private val change = 1_000_000L
    private val usage = TokenUsage(input = 1_000_000, output = 0)

    /** $2 a million before [change], $1 from then on, and rough an hour later. */
    private val price = { _: String?, _: String?, at: Long -> ModelPrice(if (at < change) 2.0 else 1.0, 0.0, rough = at >= change + 3_600_000) }

    @Test
    fun `a budget prices each request by its start`() {
        var now = change - 10_000
        val budget = RunBudget(TaskBudget(costUsd = 10.0), price = price, costKnown = true, clock = { now })
        fun cost() = budget.meter().costUsd
        budget.record(usage, "p", "m", totalMs = 5_000)
        assertEquals(2.0, cost())
        // Sent five seconds before the change, answered five after it.
        now = change + 5_000
        budget.record(usage, "p", "m", totalMs = 10_000)
        assertEquals(4.0, cost())
        budget.record(usage, "p", "m", totalMs = 5_000)
        assertEquals(5.0, cost())
        // Without a known duration it counts as sent now.
        budget.record(usage, "p", "m")
        assertEquals(6.0, cost())
        assertEquals(false, budget.meter().costRough)
        now = change + 3_600_000
        budget.record(usage, "p", "m")
        assertEquals(true, budget.meter().costRough)
    }

    @Test
    fun `a receipt prices replies, side requests and helpers by their start`() {
        fun reply(id: String, at: Long, totalMs: Long?) =
            Message(id, "c", Role.ASSISTANT, listOf(Part.Text("ok")), at, ApiFormat.OPENAI_CHAT, usage = usage, reply = ReplyInfo("p", "m", totalMs = totalMs))
        val path = listOf(
            Message("u", "c", Role.USER, listOf(Part.Text("go")), change - 50_000),
            reply("before", change - 10_000, 5_000),
            reply("across", change + 5_000, 10_000),
            reply("after", change + 20_000, 5_000),
        )
        fun usd(vararg side: TaskReceipts.Usage) =
            TaskReceipts.build(listOf(TaskRecord("t", "c", change - 60_000, change + 60_000, TaskOutcome.DONE)), path, side = side.toList(), price = price).single().cost?.usd
        assertEquals(5.0, usd())
        assertEquals(7.0, usd(TaskReceipts.Usage("p", "m", usage, change + 1_000, UsageSource.REVIEWER, totalMs = 2_000)))
        assertEquals(6.0, usd(TaskReceipts.Usage("p", "m", usage, change + 1_000, UsageSource.REVIEWER)))
    }
}
