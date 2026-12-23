package dev.locus.core.data.outbox

import dev.locus.core.agent.integrations.ReachMe
import dev.locus.core.data.tasks.TaskTiming
import dev.locus.core.database.ReachMeOutboxEntity
import dev.locus.core.model.QuietHours
import java.time.Instant
import java.time.ZoneId

/**
 * When the outbox tries again and when it stops (docs/design/reach-me-channels.md, "Outbox"). Pure, so the numbers
 * are tested apart from the queue.
 */
object OutboxPolicy {
    /** Sends in all, the first one included, before a result is given up. */
    const val MAX_ATTEMPTS = 8

    /** How long a result is worth sending: a day after it was queued (a manual retry starts the day again). */
    const val MAX_AGE_MS = 24 * 60 * 60_000L

    /** The wait after the first failed send; it doubles after each one. */
    const val FIRST_BACKOFF_MS = 60_000L

    /**
     * The longest wait between two sends. Within [MAX_ATTEMPTS] the waits top out at 64 minutes (the seventh), so the cap
     * only matters for a row whose tries were reset by Retry and that keeps failing.
     */
    const val MAX_BACKOFF_MS = 2 * 60 * 60_000L

    /** A row still "sending" after this was left by a process that died mid-send: it's sent again. */
    const val STALE_SENDING_MS = 5 * 60_000L

    /** How long a delivered row stays (Tasks shows "Delivered after retrying" meanwhile). */
    const val KEEP_DELIVERED_MS = 24 * 60 * 60_000L

    /** How long a given-up row stays, for Tasks to show it and offer Retry. */
    const val KEEP_GAVE_UP_MS = 7 * 24 * 60 * 60_000L

    /** What a row of a channel the user has since removed ends with: a code Tasks words ([OutboxError]), not text. */
    val CHANNEL_REMOVED = OutboxError.CHANNEL_REMOVED.code

    /** What a row ends with when sending threw before any channel answered (its settings couldn't be read). */
    val SEND_FAILED = OutboxError.SEND_FAILED.code

    /** The highest power of two the backoff reaches before its cap, so the shift can't overflow. */
    private const val MAX_SHIFT = 20

    /** The wait after the [attempt]th failed send: one minute, doubling, at most two hours. */
    fun backoff(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, MAX_SHIFT)
        return (FIRST_BACKOFF_MS shl shift).coerceAtMost(MAX_BACKOFF_MS)
    }

    /** Whether [row] (due now) is past its day or out of tries, so it's given up instead of sent. */
    fun spent(row: ReachMeOutboxEntity, now: Long): Boolean = row.expiresAt <= now || row.attempts >= MAX_ATTEMPTS

    /**
     * When [quiet] ends, if [now] is inside it in [zone]; null when it isn't (or there are no quiet hours). Always after
     * [now]: today's end while its time is still ahead on the clock, else tomorrow's, worked out the way a task's time of
     * day is ([TaskTiming.nextOnClock]), so an end that doesn't exist today (02:30 when the clocks jump to 03:00) doesn't
     * make tomorrow's 03:30, and one that happens twice ends the second time when the first has passed.
     */
    fun quietUntil(quiet: QuietHours?, now: Long, zone: ZoneId): Long? {
        val at = Instant.ofEpochMilli(now).atZone(zone)
        if (quiet == null || !quiet.contains(at.hour * MINUTES_PER_HOUR + at.minute)) return null
        return TaskTiming.nextOnClock(quiet.endMinute, at.toInstant(), zone).toEpochMilli()
    }

    /**
     * [rows] (one channel's, sent as one message) after the send: delivered; failed, to try again after [backoff] or
     * given up at [MAX_ATTEMPTS]; or given up because the channel is gone ([outcome] null: nothing was sent).
     */
    fun settle(rows: List<ReachMeOutboxEntity>, outcome: ReachMe.Outcome?, now: Long): List<ReachMeOutboxEntity> = rows.map { row ->
        val attempts = row.attempts + 1
        when {
            // Nothing went out, but it was a try: "after 1 try", never "after 0".
            outcome == null -> row.copy(state = ReachMeOutboxEntity.GAVE_UP, attempts = attempts, lastError = CHANNEL_REMOVED, updatedAt = now)
            outcome.error == null -> row.copy(state = ReachMeOutboxEntity.DELIVERED, attempts = attempts, lastError = null, updatedAt = now)
            attempts >= MAX_ATTEMPTS -> row.copy(state = ReachMeOutboxEntity.GAVE_UP, attempts = attempts, lastError = outcome.error, updatedAt = now)
            else -> row.copy(
                state = ReachMeOutboxEntity.QUEUED,
                attempts = attempts,
                nextAttemptAt = now + backoff(attempts),
                lastError = outcome.error,
                updatedAt = now,
            )
        }
    }

    private const val MINUTES_PER_HOUR = 60
}
