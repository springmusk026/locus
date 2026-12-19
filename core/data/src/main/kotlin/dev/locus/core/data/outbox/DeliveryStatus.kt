package dev.locus.core.data.outbox

import dev.locus.core.database.ReachMeOutboxEntity

/** Where a task's latest undelivered results stand, most pressing first. */
enum class DeliveryState {
    /** Going out now. */
    SENDING,

    /** Waiting to be sent again. */
    QUEUED,

    /** Locus stopped trying; the user can retry. */
    GAVE_UP,

    /** Sent after a failed first try (shown for a day). */
    DELIVERED,
}

/**
 * A task's results that didn't reach a reach-me channel at first, as Tasks shows them: the most pressing [state] of its
 * rows, with that state's [channels], when the earliest of them is sent again ([nextAttemptAt], for a queued one), the
 * latest error and the most tries any of them took.
 */
data class DeliveryStatus(
    val state: DeliveryState,
    val channels: List<String>,
    val nextAttemptAt: Long? = null,
    val lastError: String? = null,
    val attempts: Int = 0,
)

/**
 * The errors Locus itself records on a row, stored as these stable codes rather than English, so Tasks words them in
 * the app's language. Anything else in [DeliveryStatus.lastError] is the channel's own words, shown as they came.
 */
enum class OutboxError(val code: String) {
    /** The channel is no longer set up. */
    CHANNEL_REMOVED("locus:channel-removed"),

    /** Sending threw before the channel answered (its settings couldn't be read). */
    SEND_FAILED("locus:send-failed"),
    ;

    companion object {
        /** The error [text] stands for, or null for a channel's own words. */
        fun of(text: String?): OutboxError? = entries.firstOrNull { it.code == text }
    }
}

/** How a retry the user asked for went. */
sealed interface RetryResult {
    /** Every channel took it. */
    data object Delivered : RetryResult

    /** A channel still didn't: [error] is what it said, or an [OutboxError] code. The outbox goes on trying. */
    data class Failed(val error: String) : RetryResult

    /** The phone is offline: it's sent when the phone is back online. */
    data object Offline : RetryResult

    /** The task had nothing waiting (it was sent meanwhile). */
    data object Nothing : RetryResult
}

/** Each task's [DeliveryStatus] from the outbox's [rows] at [now]; a task with nothing to show has none. */
internal fun deliveryStatuses(rows: List<ReachMeOutboxEntity>, now: Long): Map<String, DeliveryStatus> =
    rows.mapNotNull { row -> stateOf(row, now)?.let { row to it } }
        .groupBy { (row, _) -> row.taskId }
        .mapValues { (_, rows) ->
            val state = rows.minOf { it.second }
            val shown = rows.filter { it.second == state }.map { it.first }
            DeliveryStatus(
                state = state,
                channels = shown.map { it.channel }.distinct(),
                nextAttemptAt = if (state == DeliveryState.QUEUED) shown.minOf { it.nextAttemptAt } else null,
                lastError = shown.filter { it.lastError != null }.maxByOrNull { it.updatedAt }?.lastError,
                attempts = shown.maxOf { it.attempts },
            )
        }

/**
 * How [row] counts at [now]: a send left by a process that died counts as queued ([staleSending]), a delivered row only
 * for a day and a given-up one for a week (until they're pruned). Every delivered row took more than one try: only a
 * failed first send makes a row.
 */
private fun stateOf(row: ReachMeOutboxEntity, now: Long): DeliveryState? = when (row.state) {
    ReachMeOutboxEntity.SENDING -> if (staleSending(row, now)) DeliveryState.QUEUED else DeliveryState.SENDING
    ReachMeOutboxEntity.QUEUED -> DeliveryState.QUEUED
    ReachMeOutboxEntity.GAVE_UP -> if (row.updatedAt >= now - OutboxPolicy.KEEP_GAVE_UP_MS) DeliveryState.GAVE_UP else null
    ReachMeOutboxEntity.DELIVERED -> if (row.updatedAt >= now - OutboxPolicy.KEEP_DELIVERED_MS) DeliveryState.DELIVERED else null
    else -> null
}

/**
 * Whether [row] was left "sending" by a process that died: untouched for [OutboxPolicy.STALE_SENDING_MS]. The same
 * bound as [dev.locus.core.database.ReachMeOutboxDao.due]'s, so what Tasks shows as waiting is what Retry and the
 * worker send.
 */
internal fun staleSending(row: ReachMeOutboxEntity, now: Long): Boolean =
    row.state == ReachMeOutboxEntity.SENDING && row.updatedAt <= now - OutboxPolicy.STALE_SENDING_MS
