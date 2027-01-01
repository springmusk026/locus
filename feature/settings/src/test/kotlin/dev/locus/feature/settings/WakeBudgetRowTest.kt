package dev.locus.feature.settings

import dev.locus.core.data.agent.WakeLockBudget
import org.junit.Test
import kotlin.test.assertEquals

/** The Diagnostics row "Screen-off time today: 42 min of 90 min" (docs/design/stay-awake.md). */
class WakeBudgetRowTest {
    @Test
    fun `shows whole minutes used out of the daily budget`() {
        assertEquals(42 to 90, wakeBudgetMinutes(42 * 60_000L + 59_000))
        assertEquals(0 to 90, wakeBudgetMinutes(0))
        assertEquals(90 to 90, wakeBudgetMinutes(WakeLockBudget.DAILY_BUDGET_MS))
    }

    @Test
    fun `the longer limit shows where the user allowed it`() {
        assertEquals(42 to 360, wakeBudgetMinutes(42 * 60_000L, longRuns = true))
        assertEquals(91 to 360, wakeBudgetMinutes(91 * 60_000L), "Keep going, for one run")
    }

    @Test
    fun `a negative total reads as nothing used`() {
        assertEquals(0 to 90, wakeBudgetMinutes(-5))
    }
}
