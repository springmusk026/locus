package dev.locus.core.data.repository

import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Insights' All time reads every message's stats with the unwindowed query (the table in order); a week, a month
 * and the usage widget read their window through the createdAt index (core:database MessageStatsIndexTest).
 */
class MessageStatsQueryTest {
    @Test
    fun `all time uses the unwindowed query, windows the windowed one`() = runTest {
        val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
        val analytics = AnalyticsRepository(
            g.database.messageDao, g.database.auditDao, g.database.conversationDao, g.settingsRepository, g.tasks, g.database.usageEventDao, g.directory,
        )

        analytics.report(AnalyticsPeriod.All).first()
        assertEquals(listOf("all"), g.database.statsQueries)

        g.database.statsQueries.clear()
        analytics.report(AnalyticsPeriod.Week).first()
        analytics.today().first()
        assertEquals(2, g.database.statsQueries.size)
        assertTrue(g.database.statsQueries.all { it.startsWith("since ") && it != "since 0" }, g.database.statsQueries.toString())
    }
}
