package dev.locus.core.data.outbox

import dev.locus.core.agent.integrations.ReachMe
import dev.locus.core.database.ReachMeOutboxEntity
import dev.locus.core.model.QuietHours
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The outbox's numbers (docs/design/reach-me-channels.md, "Outbox"): the waits, the caps, quiet hours and how a send ends. */
class OutboxPolicyTest {
    private val minute = 60_000L

    private fun row(attempts: Int = 1, expiresAt: Long = 10_000_000L) = ReachMeOutboxEntity(
        id = "r", taskId = "t", conversationId = "c", channel = ReachMe.TELEGRAM, title = "Weather", body = "Rain.", createdAt = 0,
        expiresAt = expiresAt, attempts = attempts, nextAttemptAt = 0, state = ReachMeOutboxEntity.QUEUED, lastError = "HTTP 502", updatedAt = 0,
    )

    @Test
    fun `the wait starts at a minute, doubles, and is capped at two hours`() {
        assertEquals(listOf(1L, 2, 4, 8, 16, 32, 64, 120, 120).map { it * minute }, (1..9).map(OutboxPolicy::backoff))
        // Within the eight tries a row gets, the seven waits top out at 64 minutes: the cap is never reached there.
        assertEquals(64 * minute, (1 until OutboxPolicy.MAX_ATTEMPTS).maxOf(OutboxPolicy::backoff))
        assertEquals(120 * minute, OutboxPolicy.backoff(1_000))
        // A count below one (a manual retry resets it to 0) waits the first minute, never less.
        assertEquals(minute, OutboxPolicy.backoff(0))
    }

    @Test
    fun `a row is spent past its day or after eight tries`() {
        assertFalse(OutboxPolicy.spent(row(attempts = 7), now = 5))
        assertTrue(OutboxPolicy.spent(row(attempts = 8), now = 5))
        assertTrue(OutboxPolicy.spent(row(expiresAt = 5), now = 5))
        assertEquals(24 * 60 * minute, OutboxPolicy.MAX_AGE_MS)
    }

    @Test
    fun `quiet hours hold a row until they end, today or tomorrow`() {
        val zone: ZoneId = ZoneOffset.UTC
        fun at(day: Int, h: Int, m: Int) = LocalDateTime.of(2026, 5, day, h, m).toInstant(ZoneOffset.UTC).toEpochMilli()
        val night = QuietHours(22 * 60, 7 * 60)
        assertEquals(at(2, 7, 0), OutboxPolicy.quietUntil(night, at(1, 23, 30), zone))
        assertEquals(at(2, 7, 0), OutboxPolicy.quietUntil(night, at(2, 3, 15), zone))
        assertNull(OutboxPolicy.quietUntil(night, at(2, 7, 0), zone))
        assertNull(OutboxPolicy.quietUntil(night, at(2, 12, 0), zone))
        assertNull(OutboxPolicy.quietUntil(null, at(2, 3, 0), zone))
        // Equal ends are no quiet time at all.
        assertNull(OutboxPolicy.quietUntil(QuietHours(60, 60), at(2, 1, 0), zone))
        assertEquals(at(2, 14, 0), OutboxPolicy.quietUntil(QuietHours(12 * 60, 14 * 60), at(2, 13, 59), zone))
    }

    @Test
    fun `quiet hours end at their time on the clock when the clocks go forward`() {
        val zone = ZoneId.of("America/New_York")
        fun at(day: Int, h: Int, m: Int) = LocalDateTime.of(2026, 3, day, h, m).atZone(zone).toInstant().toEpochMilli()
        // On 8 March the clocks jump from 02:00 to 03:00: an end at 02:30 that night is 03:30.
        val night = QuietHours(22 * 60, 2 * 60 + 30)
        assertEquals(at(8, 3, 30), OutboxPolicy.quietUntil(night, at(7, 23, 30), zone))
        assertEquals(at(8, 3, 30), OutboxPolicy.quietUntil(night, at(8, 1, 50), zone))
        // Quiet from 03:00 to 02:30 the next day: at 04:00 on the 8th it ends on the 9th at 02:30, not at 03:30.
        val day = QuietHours(3 * 60, 2 * 60 + 30)
        assertEquals(at(9, 2, 30), OutboxPolicy.quietUntil(day, at(8, 4, 0), zone))
        assertEquals(at(9, 2, 30), OutboxPolicy.quietUntil(day, at(8, 3, 10), zone))
    }

    @Test
    fun `quiet hours end after now when the clocks go back, never a day later`() {
        val zone = ZoneId.of("America/New_York")
        // On 1 November 01:00 to 02:00 happens twice: 05:00 to 06:00 UTC, then 06:00 to 07:00.
        val night = QuietHours(22 * 60, 60 + 30)
        val first = java.time.Instant.parse("2026-11-01T05:10:00Z").toEpochMilli()
        val second = java.time.Instant.parse("2026-11-01T06:10:00Z").toEpochMilli()
        assertEquals(java.time.Instant.parse("2026-11-01T05:30:00Z").toEpochMilli(), OutboxPolicy.quietUntil(night, first, zone))
        assertEquals(java.time.Instant.parse("2026-11-01T06:30:00Z").toEpochMilli(), OutboxPolicy.quietUntil(night, second, zone))
        // From the evening before: the first 01:30.
        val evening = LocalDateTime.of(2026, 10, 31, 23, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals(java.time.Instant.parse("2026-11-01T05:30:00Z").toEpochMilli(), OutboxPolicy.quietUntil(night, evening, zone))
    }

    @Test
    fun `a send ends delivered, queued with a longer wait, given up at the last try, or given up with the channel gone`() {
        val now = 1_000_000L
        val delivered = OutboxPolicy.settle(listOf(row()), ReachMe.Outcome(ReachMe.TELEGRAM, null), now).single()
        assertEquals(ReachMeOutboxEntity.DELIVERED, delivered.state)
        assertEquals(2, delivered.attempts)
        assertNull(delivered.lastError)

        val again = OutboxPolicy.settle(listOf(row(attempts = 2)), ReachMe.Outcome(ReachMe.TELEGRAM, "HTTP 503"), now).single()
        assertEquals(ReachMeOutboxEntity.QUEUED, again.state)
        assertEquals(3, again.attempts)
        assertEquals(now + 4 * minute, again.nextAttemptAt)
        assertEquals("HTTP 503", again.lastError)

        val last = OutboxPolicy.settle(listOf(row(attempts = 7)), ReachMe.Outcome(ReachMe.TELEGRAM, "HTTP 503"), now).single()
        assertEquals(ReachMeOutboxEntity.GAVE_UP, last.state)
        assertEquals(8, last.attempts)

        val removed = OutboxPolicy.settle(listOf(row()), null, now).single()
        assertEquals(ReachMeOutboxEntity.GAVE_UP, removed.state)
        assertEquals(OutboxPolicy.CHANNEL_REMOVED, removed.lastError)
        // The try counts, so Tasks never says "after 0 tries".
        assertEquals(2, removed.attempts)
        assertEquals(OutboxError.CHANNEL_REMOVED, OutboxError.of(removed.lastError))
        assertNull(OutboxError.of("HTTP 502"))
    }

    @Test
    fun `a task's status is its most pressing row, and a delivered one shows for a day`() {
        val now = 100 * 60 * minute
        val queued = row().copy(id = "a", nextAttemptAt = now + 5 * minute)
        val gaveUp = row().copy(id = "b", channel = ReachMe.NTFY, state = ReachMeOutboxEntity.GAVE_UP, attempts = 8)
        assertEquals(
            DeliveryStatus(DeliveryState.QUEUED, listOf(ReachMe.TELEGRAM), now + 5 * minute, "HTTP 502", 1),
            deliveryStatuses(listOf(queued, gaveUp), now).getValue("t"),
        )
        val sending = row().copy(id = "c", state = ReachMeOutboxEntity.SENDING, updatedAt = now - minute)
        assertEquals(DeliveryState.SENDING, deliveryStatuses(listOf(queued, gaveUp, sending), now).getValue("t").state)
        // A send left by a process that died counts as queued.
        val stale = sending.copy(updatedAt = now - 6 * minute)
        assertEquals(DeliveryState.QUEUED, deliveryStatuses(listOf(stale), now).getValue("t").state)
        assertEquals(DeliveryState.GAVE_UP, deliveryStatuses(listOf(gaveUp), now).getValue("t").state)
        val delivered = row().copy(state = ReachMeOutboxEntity.DELIVERED, updatedAt = now - 60 * minute)
        assertEquals(DeliveryState.DELIVERED, deliveryStatuses(listOf(delivered), now).getValue("t").state)
        assertEquals(emptyMap(), deliveryStatuses(listOf(delivered.copy(updatedAt = now - 25 * 60 * minute)), now))
        // Given up more than a week ago: gone from Tasks, even before it's pruned.
        assertEquals(emptyMap(), deliveryStatuses(listOf(gaveUp.copy(updatedAt = now - OutboxPolicy.KEEP_GAVE_UP_MS - 1)), now))
        // Stale exactly at the bound, as the due query takes it.
        assertEquals(DeliveryState.QUEUED, deliveryStatuses(listOf(sending.copy(updatedAt = now - OutboxPolicy.STALE_SENDING_MS)), now).getValue("t").state)
    }
}
