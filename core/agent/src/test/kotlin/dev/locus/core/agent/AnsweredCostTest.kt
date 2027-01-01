package dev.locus.core.agent

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ChargedPart
import dev.locus.core.model.Message
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.Part
import dev.locus.core.model.ReceiptCost
import dev.locus.core.model.ReplyInfo
import dev.locus.core.model.Role
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskReceipt
import dev.locus.core.model.TaskRecord
import dev.locus.core.model.TokenUsage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Budgets, receipts and helper costs count what a request really ran as (docs/design/cost.md, "The model that answered"). */
class AnsweredCostTest {
    private val prices = mapOf("big" to ModelPrice(10.0, 100.0), "small" to ModelPrice(1.0, 10.0))

    /** $2.00 on "big", $0.20 on "small". */
    private val usage = TokenUsage(input = 100_000, output = 10_000)

    private fun budget(dollars: Double, vararg requests: Pair<String, TokenUsage>) =
        RunBudget(TaskBudget(costUsd = dollars), price = { _, m, _ -> prices[m] }, costKnown = true).apply { requests.forEach { (m, u) -> record(u, "p", m) } }

    private fun receipt(vararg requests: Pair<String, TokenUsage>): TaskReceipt {
        val replies = requests.mapIndexed { i, (m, u) ->
            Message("a$i", "c", Role.ASSISTANT, listOf(Part.Text("ok")), 10L + i, ApiFormat.OPENAI_CHAT, usage = u, reply = ReplyInfo("p", m, fallbackFrom = u.askedModel))
        }
        val path = listOf(Message("u", "c", Role.USER, listOf(Part.Text("go")), 1)) + replies
        return TaskReceipts.build(listOf(TaskRecord("t", "c", 1, 100, TaskOutcome.DONE)), path, price = { _, m, _ -> prices[m] }).single()
    }

    @Test
    fun `a budget and a receipt price the model that answered`() {
        val served = "small" to usage.copy(askedModel = "big")
        assertEquals(0.2, budget(1.0, served).meter().costUsd!!, 1e-9)
        assertNull(budget(1.0, served).exceeded())
        val cost = receipt(served).cost!!
        assertEquals(0.2, cost.usd, 1e-9)
        assertFalse(cost.rough)
    }

    @Test
    fun `an unlisted model is counted at the asked one's price, and the figure is rough, not a floor`() {
        val unlisted = "unlisted" to usage.copy(askedModel = "big")
        val spent = budget(1.0, unlisted)
        assertEquals(BudgetLimit.COST, spent.exceeded())
        assertTrue(spent.meter().costRough)
        assertFalse(spent.meter().costPartial)
        val r = receipt("big" to usage, unlisted)
        assertEquals(4.0, r.cost!!.usd, 1e-9)
        assertTrue(r.cost!!.rough)
        assertFalse(r.cost!!.partial)
        assertTrue("- Cost: ≈$4.00 (rough estimate from models.dev prices)" in TaskReceipts.exportText(r))
    }

    @Test
    fun `a budget stops at the charged amount, not at the estimate`() {
        // Estimated at $2.00 each, charged $0.30: three stay under a dollar, a fourth passes it.
        val request = "big" to usage.copy(chargedUsd = 0.3)
        val under = budget(1.0, request, request, request)
        assertNull(under.exceeded())
        assertEquals(0.9, under.meter().costUsd!!, 1e-9)
        assertEquals(ChargedPart.ALL, under.meter().costCharged)
        assertTrue("· $0.90 ·" in BudgetText.used(under.meter()))
        assertEquals(BudgetLimit.COST, budget(1.0, request, request, request, request).exceeded())
        // And a charge over the estimate stops it sooner.
        assertEquals(BudgetLimit.COST, budget(1.0, "small" to usage.copy(chargedUsd = 1.5)).exceeded())
        val mixed = budget(9.0, request, "big" to usage).meter()
        assertEquals(2.3, mixed.costUsd!!, 1e-9)
        assertEquals(ChargedPart.SOME, mixed.costCharged)
    }

    @Test
    fun `without listed prices a budget shows a cost only while all of it was charged`() {
        val budget = RunBudget(TaskBudget(tokens = 1_000_000, costUsd = 0.1), costKnown = false, costUnavailable = "off")
        assertNull(budget.meter().costUsd)
        budget.record(usage.copy(chargedUsd = 0.3), "p", "big")
        val charged = budget.meter()
        assertEquals(0.3, charged.costUsd!!, 1e-9)
        assertEquals(ChargedPart.ALL, charged.costCharged)
        assertTrue("· $0.30 ·" in BudgetText.used(charged))
        // The limit still needs a price before the task starts.
        assertNull(charged.costLimit)
        assertEquals("off", charged.costUnavailable)
        assertNull(budget.exceeded())
        budget.record(usage, "p", "big")
        assertNull(budget.meter().costUsd)
    }

    @Test
    fun `a receipt says what was charged, and when only part of it was`() {
        val request = "unlisted" to usage.copy(chargedUsd = 0.3)
        val all = receipt(request, request)
        assertEquals(ReceiptCost(0.6, partial = false, charged = ChargedPart.ALL), all.cost)
        assertEquals("$0.60", TaskReceipts.costLabel(all))
        assertTrue("- Cost: $0.60 (charged by OpenRouter)" in TaskReceipts.exportText(all))
        val some = receipt(request, "big" to usage)
        assertEquals(ReceiptCost(2.3, partial = false, charged = ChargedPart.SOME), some.cost)
        assertEquals("≈$2.30", TaskReceipts.costLabel(some))
        assertEquals(ChargedPart.NONE, receipt("big" to usage).cost!!.charged)
        // Planning and running: exact only when both were charged.
        val plan = dev.locus.core.model.ReceiptPlan(listOf("big"), all.cost, 2)
        assertEquals(ChargedPart.ALL, TaskReceipts.withPlanCost(all.copy(plan = plan))!!.charged)
        assertEquals(ChargedPart.SOME, TaskReceipts.withPlanCost(receipt("big" to usage).copy(plan = plan))!!.charged)
    }

    @Test
    fun `a picture's own price reaches the cost limit that its tokens at the price of text wouldn't`() {
        val painter = ModelPrice(1.0, 10.0, imageOutput = 40.0)
        fun limited(price: ModelPrice) = RunBudget(TaskBudget(costUsd = 0.4), price = { _, _, _ -> price }, costKnown = true)
            .apply { record(usage.copy(imageOutput = 8_000), "p", "painter") }
        assertEquals(BudgetLimit.COST, limited(painter).exceeded())
        assertFalse(limited(painter).meter().costPartial)
        // Without that price the limit has only the floor to go by, and every figure says so.
        val floor = limited(painter.copy(imageOutput = null))
        assertNull(floor.exceeded())
        assertTrue("about $0.20 or more" in BudgetText.used(floor.meter()))
    }

    @Test
    fun `a receipt and a helper's row say at least for a picture without a price`() {
        val request = "big" to usage.copy(imageOutput = 0)
        val r = receipt(request, "big" to usage)
        assertTrue(r.cost!!.partial)
        assertEquals("≈$4.00+", TaskReceipts.costLabel(r))
        assertTrue("- Cost: ≈$4.00+ (at least; estimate from models.dev prices)" in TaskReceipts.exportText(r))
        val helper = HelperSpend().plus(request.second, prices["big"])
        assertEquals("≈$2.00+", helper.label)
        assertEquals("≈$4.00+", (HelperSpend().plus(usage, prices["big"]) + helper).label)
        assertEquals("≈$0.00+", HelperSpend.costLabel(0.004, partial = true))
    }

    @Test
    fun `another service tier makes the figure rough, the standard one doesn't`() {
        assertTrue(budget(9.0, "big" to usage.copy(serviceTier = "flex")).meter().costRough)
        assertTrue(receipt("big" to usage.copy(serviceTier = "priority")).cost!!.rough)
        assertTrue(receipt("big" to usage.copy(serviceTier = "priority")).cost!!.partial, "it costs more than the standard tier")
        assertFalse(budget(9.0, "big" to usage).meter().costRough)
        assertFalse(receipt("big" to usage).cost!!.rough)
    }
}
