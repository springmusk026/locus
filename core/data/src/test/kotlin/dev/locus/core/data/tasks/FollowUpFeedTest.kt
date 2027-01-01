package dev.locus.core.data.tasks

import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals

class FollowUpFeedTest {
    @Test
    fun `those to come are listed soonest first, and a locked chat isn't named`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings())
        val open = g.conversations.create(null)
        val locked = g.conversations.create(null)
        val gone = g.conversations.create(null)
        g.settingsRepository.setAppLock { it.copy(enabled = true, lockedChats = setOf(locked.id)) }
        val day = System.currentTimeMillis() / DAY * DAY + 2 * DAY
        val later = g.followUps.add(open.id, day + NOON, "Parcel", "x")
        val sooner = g.followUps.add(locked.id, day + NOON - DAY, "Secret", "x")
        g.followUps.cancel(g.followUps.add(gone.id, day + NOON, "Gone", "x").id)
        val feed = FollowUpFeed(g.followUps, g.conversations, AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope))
        val waiting = feed.waiting.first { list -> list.any { it.chatTitle != null } }
        assertEquals(listOf(WaitingFollowUp(sooner, null), WaitingFollowUp(later, open.title)), waiting)
    }

    private companion object {
        const val DAY = 86_400_000L
        const val NOON = DAY / 2
    }
}
