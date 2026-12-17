package dev.locus.core.browser

import org.junit.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A page that starts downloads on its own can't fill the phone's storage (#543). */
class DownloadBudgetTest {
    private var now = 0L
    private val mb = 1024L * 1024

    @Test
    fun `a page on a timer is stopped after the count, until the window moves on`() {
        val budget = DownloadBudget({ now }, windowMs = 600_000, maxCount = 3, maxBytes = 1_000 * mb, maxInFlight = 10)
        repeat(3) {
            assertNull(budget.refusal(1))
            budget.start(); budget.finish(1)
            now += 1_000
        }
        assertTrue(budget.refusal(1)!!.contains("3 downloads"))
        now += 600_000
        assertNull(budget.refusal(1))
    }

    @Test
    fun `the bytes written in the window are capped, counting a declared size`() {
        val budget = DownloadBudget({ now }, maxCount = 100, maxBytes = 300 * mb, maxInFlight = 10)
        budget.start(); budget.finish(200 * mb)
        assertNull(budget.refusal(50 * mb))
        assertNotNull(budget.refusal(150 * mb), "would go over")
        budget.start(); budget.finish(150 * mb)
        assertNotNull(budget.refusal(-1), "already over, size unknown")
    }

    @Test
    fun `a page can't keep filling storage window after window`() {
        val budget = DownloadBudget({ now }, windowMs = 600_000, maxCount = 100, maxBytes = 1_000 * mb, maxInFlight = 10, maxTotalBytes = 2_000 * mb)
        repeat(2) {
            assertNull(budget.refusal(-1))
            budget.start(); budget.finish(1_000 * mb)
            now += 600_000
        }
        assertTrue(budget.refusal(-1)!!.contains("2000 MB"), "the session's total is spent although the window moved on")
    }

    @Test
    fun `only a few run at once`() {
        val budget = DownloadBudget({ now }, maxInFlight = 2)
        budget.start(); budget.start()
        assertNotNull(budget.refusal(1))
        budget.finish(0)
        assertNull(budget.refusal(1))
    }
}
