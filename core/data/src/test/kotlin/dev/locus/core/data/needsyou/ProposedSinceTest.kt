package dev.locus.core.data.needsyou

import dev.locus.core.agent.ProposalDraft
import dev.locus.core.agent.ProposalReceipt
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * What TaskWorker asks before folding a run's result notification into Needs you's summary, and how proposals from
 * repeated runs of a task are kept to one card (docs/design/needs-you.md).
 */
class ProposedSinceTest {
    private fun draft(chat: String, n: Int) = ProposalDraft(chat, "call-$n", "write_file", """{"path":"notes/$n.md","content":"x"}""", "Write notes/$n.md", null, emptySet(), emptySet(), null)

    @Test
    fun `only waiting proposals this run's chat made at or after its start count`() = runTest {
        val g = TestGraph(backgroundScope)
        val chat = g.conversations.create(null).id
        g.proposalClock = 1_000L
        g.proposals.record(ProposalOrigin("t", "Morning plan"), draft(chat, 1))
        // A run that started after that proposal proposed nothing itself.
        assertFalse(g.proposals.proposedIn(chat, 2_000L))

        g.proposalClock = 3_000L
        g.proposals.record(ProposalOrigin("t", "Morning plan"), draft(chat, 2))
        assertTrue(g.proposals.proposedIn(chat, 2_000L))

        // Expired by the time the run ends: nothing to announce.
        g.proposalClock = 3_000L + dev.locus.core.agent.Proposals.EXPIRY_MS + 1
        assertFalse(g.proposals.proposedIn(chat, 2_000L))
    }

    @Test
    fun `another task's proposal doesn't hide this run's result`() = runTest {
        // #536: any proposal anywhere since the run started dropped its result notification.
        val g = TestGraph(backgroundScope)
        val a = g.conversations.create(null).id
        val b = g.conversations.create(null).id
        g.proposalClock = 3_000L
        g.proposals.record(ProposalOrigin("task-a", "Mail digest"), draft(a, 1))
        assertTrue(g.proposals.proposedIn(a, 2_000L))
        assertFalse(g.proposals.proposedIn(b, 2_000L))
    }

    @Test
    fun `a task's later runs proposing the same call add no second card`() = runTest {
        // #536: every run has a chat of its own, so the per-chat check let an hourly task pile up identical cards.
        val g = TestGraph(backgroundScope)
        val run1 = g.conversations.create(null).id
        val run2 = g.conversations.create(null).id
        val other = g.conversations.create(null).id
        val first = assertIs<ProposalReceipt.Recorded>(g.proposals.record(ProposalOrigin("hourly", "Reply to Ana"), draft(run1, 1)))
        val again = assertIs<ProposalReceipt.Recorded>(g.proposals.record(ProposalOrigin("hourly", "Reply to Ana"), draft(run2, 1)))
        assertEquals(first.id, again.id)
        assertTrue(again.duplicate)
        // Another task asking for the same call is its own card.
        val elsewhere = assertIs<ProposalReceipt.Recorded>(g.proposals.record(ProposalOrigin("weekly", "Notes"), draft(other, 1)))
        assertNotEquals(first.id, elsewhere.id)
        assertEquals(2, g.proposals.open.first().size)

        // Once the first is declined, a later run may ask again.
        g.proposals.decline(first.id)
        val after = assertIs<ProposalReceipt.Recorded>(g.proposals.record(ProposalOrigin("hourly", "Reply to Ana"), draft(run2, 1)))
        assertNotEquals(first.id, after.id)
    }

    @Test
    fun `settled proposals leave the list, and old ones are pruned`() = runTest {
        val g = TestGraph(backgroundScope)
        val chat = g.conversations.create(null).id
        g.proposalClock = 1_000L
        val declined = assertIs<ProposalReceipt.Recorded>(g.proposals.record(ProposalOrigin("t", "Notes"), draft(chat, 1))).id
        val expired = assertIs<ProposalReceipt.Recorded>(g.proposals.record(ProposalOrigin("t", "Notes"), draft(chat, 2))).id
        g.proposals.decline(declined)
        // Settled ones aren't loaded for the list at all.
        assertEquals(listOf(expired), g.proposals.open.first().map { it.id })

        g.proposalClock = 1_000L + ProposalRepository.KEEP_SETTLED_MS
        val recent = assertIs<ProposalReceipt.Recorded>(g.proposals.record(ProposalOrigin("t", "Notes"), draft(chat, 3))).id
        g.proposalClock += 1
        g.proposals.recoverInterrupted()
        // Both made 30 days ago go, the declined one and the one long expired; the recent one stays.
        assertEquals(listOf(recent), g.database.proposalRows.map { it.id })
    }
}
