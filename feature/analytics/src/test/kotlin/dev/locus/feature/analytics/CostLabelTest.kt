package dev.locus.feature.analytics

import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.repository.AnalyticsPeriod
import dev.locus.core.data.repository.AnalyticsReport
import dev.locus.core.data.repository.CostEstimate
import dev.locus.core.data.repository.CostReport
import dev.locus.core.data.repository.TokenTotals
import dev.locus.core.data.repository.ToolStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Runs on Robolectric so the labels and notes are checked in the module's English strings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CostLabelTest {
    private val res: Resources get() = ApplicationProvider.getApplicationContext<Context>().resources

    @Test
    fun `a spend with no prices is unknown, never zero`() {
        assertEquals("Unknown", costLabel(res, CostEstimate(unpriced = 3)))
        assertEquals("–", costLabel(res, CostEstimate()))
    }

    @Test
    fun `priced spends are marked as estimates, and as a floor when some requests had no price`() {
        assertEquals("≈$1.24", costLabel(res, CostEstimate(usd = 1.237, priced = 2)))
        assertEquals("≈$1.24+", costLabel(res, CostEstimate(usd = 1.237, priced = 2, unpriced = 1)))
        assertEquals("<$0.01", costLabel(res, CostEstimate(usd = 0.004, priced = 1)))
        assertEquals("a picture without a price", "≈$1.24+", costLabel(res, CostEstimate(usd = 1.237, priced = 2, atLeast = 1)))
        // All of it is what was charged: no "about". Part of it: still an estimate.
        assertEquals("$1.24", costLabel(res, CostEstimate(usd = 1.237, priced = 2, charged = 2)))
        assertEquals("≈$1.24", costLabel(res, CostEstimate(usd = 1.237, priced = 2, charged = 1)))
        // A model on the phone: priced, and free.
        assertEquals("$0.00", costLabel(res, CostEstimate(usd = 0.0, priced = 1)))
    }

    @Test
    fun `the note says why the spend reads as it does`() {
        assertTrue(costNote(res, CostReport(pricesOn = false))!!.contains("which is off"))
        assertTrue(costNote(res, CostReport(pricesOn = true, month = CostEstimate(unpriced = 2)))!!.contains("unknown"))
        assertTrue(costNote(res, CostReport(pricesOn = true, month = CostEstimate(usd = 1.0, priced = 3, unpriced = 1)))!!.contains("1 of 4 requests"))
        assertNull(costNote(res, CostReport(pricesOn = true)))
        val charged = CostReport(pricesOn = false, month = CostEstimate(usd = 1.0, priced = 3, charged = 3))
        assertEquals("This is what OpenRouter says it charged.", costNote(res, charged))
        assertEquals("This is what OpenRouter says it charged.", costNote(res, charged.copy(pricesOn = true), catalogLoaded = false))
        assertNull(costAction(charged.copy(pricesOn = true), catalogLoaded = false, PricesSetup.Idle))
        assertNull(costAction(charged, catalogLoaded = false, PricesSetup.Idle))
        // The shown period reaches further back than 30 days and has a request without a price.
        val older = charged.copy(period = CostEstimate(usd = 1.0, priced = 3, unpriced = 1, charged = 3))
        assertEquals(CostAction.TurnOn, costAction(older, catalogLoaded = false, PricesSetup.Idle))
        assertTrue(costNote(res, older) != costNote(res, charged))
        assertTrue(costNote(res, charged.copy(pricesOn = true), setup = PricesSetup.Failed)!!.startsWith("Couldn't download"))
    }

    @Test
    fun `the smaller spends leave out the period the big number is about`() {
        fun labels(period: AnalyticsPeriod, cost: CostReport) = otherSpends(
            AnalyticsReport(
                period = period, from = 0, to = 1, bucketDays = 1, buckets = emptyList(), tokens = TokenTotals(), requests = 3,
                replyMedianMs = null, replyP95Ms = null, models = emptyList(), tools = ToolStats(), chats = emptyList(), tasks = emptyList(), taskRuns = 0, cost = cost,
            ),
        ).map { res.getString(it.first) }
        val spent = CostEstimate(usd = 1.0, priced = 3)
        val cost = CostReport(pricesOn = true, today = spent, week = spent, month = spent, period = spent)
        assertEquals(listOf("Today", "30 days"), labels(AnalyticsPeriod.Week, cost))
        assertEquals(listOf("Today", "7 days"), labels(AnalyticsPeriod.Month, cost))
        // Without a priced request in the period the big number is tokens, so its spend isn't said twice.
        assertEquals(listOf("Today", "7 days", "30 days"), labels(AnalyticsPeriod.Week, cost.copy(period = CostEstimate())))
    }

    @Test
    fun `the card offers to turn prices on, and to try again when they didn't load`() {
        val off = CostReport(pricesOn = false)
        val on = CostReport(pricesOn = true)
        assertEquals(CostAction.TurnOn, costAction(off, catalogLoaded = false, setup = PricesSetup.Idle))
        // While fetching there's nothing to tap twice; the note says what's happening.
        assertNull(costAction(off, catalogLoaded = false, setup = PricesSetup.Fetching))
        assertTrue(costNote(res, off, catalogLoaded = false, setup = PricesSetup.Fetching)!!.startsWith("Fetching"))
        assertEquals(CostAction.TryAgain, costAction(on, catalogLoaded = false, setup = PricesSetup.Failed))
        assertTrue(costNote(res, on, catalogLoaded = false, setup = PricesSetup.Failed)!!.startsWith("Couldn't download"))
        // On but not loaded yet (or a fetch at start failed quietly): unknown, with a way to fetch again.
        assertEquals(CostAction.TryAgain, costAction(on, catalogLoaded = false, setup = PricesSetup.Idle))
        assertTrue(costNote(res, on, catalogLoaded = false)!!.contains("haven't loaded"))
        assertNull(costAction(on, catalogLoaded = true, setup = PricesSetup.Idle))
    }

    @Test
    fun `a missing list is said, with Try again, whenever a request has no price for it`() {
        // Three that need no list (charged, or a model on the phone), and 14 from another provider that do.
        val mixed = CostEstimate(usd = 0.5, priced = 3, unpriced = 14, charged = 2)
        for (cost in listOf(CostReport(pricesOn = true, month = mixed, period = mixed), CostReport(pricesOn = true, month = CostEstimate(priced = 3), period = mixed))) {
            assertEquals(CostAction.TryAgain, costAction(cost, catalogLoaded = false, setup = PricesSetup.Idle))
            assertEquals("Prices from models.dev haven't loaded yet, so this leaves out some requests.", costNote(res, cost, catalogLoaded = false))
        }
        // Nothing to fetch it for: every request has its price without the list.
        val known = CostEstimate(usd = 0.5, priced = 3, charged = 2)
        val all = CostReport(pricesOn = true, month = known, period = known)
        assertNull(costAction(all, catalogLoaded = false, setup = PricesSetup.Idle))
        assertFalse(costNote(res, all, catalogLoaded = false).orEmpty().contains("haven't loaded"))
        // The list is there and has no price for some: said as that.
        val listed = CostReport(pricesOn = true, month = mixed, period = mixed)
        assertNull(costAction(listed, catalogLoaded = true, setup = PricesSetup.Idle))
        assertTrue(costNote(res, listed)!!.contains("14 of 17 requests"))
    }

    // #320: Insights wrote costs the US way and dates in a fixed order, whatever the language.
    private fun plain(s: String) = s.replace('\u00A0', ' ').replace('\u202F', ' ')
    private val tuesday = 1_794_301_500_000 // 10 November 2026, 09:05 UTC

    @Test
    fun `in English the chart's day and the spend read as before`() {
        assertEquals("Nov 10", chartDate(res, tuesday, java.time.ZoneOffset.UTC))
    }

    @Test
    @Config(qualifiers = "es")
    fun `in Spanish costs and dates are written the Spanish way`() {
        assertEquals("≈1,24 US$", plain(costLabel(res, CostEstimate(usd = 1.237, priced = 2))))
        assertEquals("≈1,24 US$+", plain(costLabel(res, CostEstimate(usd = 1.237, priced = 2, unpriced = 1))))
        assertEquals("<0,01 US$", plain(costLabel(res, CostEstimate(usd = 0.004, priced = 1))))
        assertEquals("0,00 US$", plain(costLabel(res, CostEstimate(usd = 0.0, priced = 1))))
        assertEquals("10 nov", chartDate(res, tuesday, java.time.ZoneOffset.UTC))
    }

    @Test
    @Config(qualifiers = "pt")
    fun `in Portuguese costs and dates are written the Portuguese way`() {
        assertEquals("≈US$ 1,24", plain(costLabel(res, CostEstimate(usd = 1.237, priced = 2))))
        assertEquals("10 de nov.", chartDate(res, tuesday, java.time.ZoneOffset.UTC))
    }

    @Test
    @Config(qualifiers = "b+zh+Hans")
    fun `in Chinese costs and dates are written the Chinese way`() {
        assertEquals("约 US$1.24", plain(costLabel(res, CostEstimate(usd = 1.237, priced = 2))))
        assertEquals("11月10日", chartDate(res, tuesday, java.time.ZoneOffset.UTC))
    }
}
