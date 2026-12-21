package dev.locus.core.data.agent

/**
 * A stretch of wake-lock time that has begun and not yet been recorded (docs/design/stay-awake.md): one arm of the
 * run lock, or one job. [WakeLockBudget] keeps it in its store while it lasts, so that if the process dies before
 * the stretch is recorded, the next process can still count it.
 *
 * [startWall] is epoch milliseconds, [startElapsed] is `SystemClock.elapsedRealtime()`, [bootCount] is
 * `Settings.Global.BOOT_COUNT` (null when it couldn't be read). [capMs] is the longest the stretch can have lasted
 * at all: the arm's timeout, or the job's execution limit. [fallbackCapMs] (at most [capMs]) is the longest it is
 * counted for when the time of the process's death is unknown: a live run lock settles each arm within its refresh,
 * so a note older than that belongs to a process that had died.
 */
internal data class PendingStretch(
    val id: Long,
    val startWall: Long,
    val startElapsed: Long,
    val bootCount: Int?,
    val capMs: Long,
    val fallbackCapMs: Long = capMs,
) {
    /**
     * How long this stretch can be counted for, found at a later start of the process (the one that began it is
     * dead). The system lets a process's wake locks go when it dies (and JobScheduler its job's), so the stretch
     * lasted until the death at most. [exitAt] is that death on the wall clock (`ApplicationExitInfo.getTimestamp`),
     * when known: the time from [startWall] to it, on the same boot no more than the elapsed clock has run since,
     * at most [capMs].
     *
     * Without [exitAt], the time to now bounds it, at most [fallbackCapMs]. On the same boot (both boot counts known
     * and equal) the elapsed clock still runs from [startElapsed], and it can't jump, so it gives the time since the
     * start. After a reboot, or when either boot count is unknown, the elapsed clock started again from zero, and the
     * wall-clock time since [startWall] is the only bound left; a wall clock that went back past the start gives 0.
     */
    fun recoveredMs(nowWall: Long, nowElapsed: Long, bootNow: Int?, exitAt: Long? = null): Long {
        val since = if (sameBoot(bootNow)) nowElapsed - startElapsed else nowWall - startWall
        if (exitAt == null) return since.coerceIn(0, fallbackCapMs)
        val toExit = exitAt - startWall
        return (if (sameBoot(bootNow)) minOf(toExit, since) else toExit).coerceIn(0, capMs)
    }

    /**
     * When the [durationMs] found by [recoveredMs] ended, on the wall clock as it reads now ([nowWall]). On the same
     * boot the elapsed clock tells how long ago that was, whatever the wall clock did since the start (put back, or
     * corrected forward), so the end is that much before [nowWall]. Otherwise [startWall] + [durationMs].
     */
    fun recoveredEnd(durationMs: Long, nowWall: Long, nowElapsed: Long, bootNow: Int?): Long {
        if (!sameBoot(bootNow)) return startWall + durationMs
        return nowWall - (nowElapsed - startElapsed - durationMs).coerceAtLeast(0)
    }

    fun sameBoot(bootNow: Int?) = bootCount != null && bootNow != null && bootCount == bootNow
}

internal fun encodePending(stretches: List<PendingStretch>): String = stretches.joinToString(";") {
    "${it.id}:${it.startWall}:${it.startElapsed}:${it.bootCount ?: ""}:${it.capMs}:${it.fallbackCapMs}"
}

/**
 * The stretches in [text]; a part that doesn't read as one (wrong field count, not a number, no cap) is dropped. A
 * fallback cap above the cap reads as the cap.
 */
internal fun decodePending(text: String): List<PendingStretch> = text.split(';').mapNotNull { part ->
    val fields = part.split(':').takeIf { it.size == PENDING_FIELDS } ?: return@mapNotNull null
    val boot = fields[BOOT_FIELD].let { if (it.isEmpty()) null else it.toIntOrNull() ?: return@mapNotNull null }
    // The id, the two starts and the two caps, in that order.
    val numbers = fields.filterIndexed { i, _ -> i != BOOT_FIELD }.map { it.toLongOrNull() ?: return@mapNotNull null }
    val (id, wall, elapsed) = numbers
    val (cap, fallback) = numbers.takeLast(2)
    PendingStretch(id, wall, elapsed, boot, cap, fallback.coerceAtMost(cap)).takeIf { cap > 0 && fallback > 0 }
}

private const val PENDING_FIELDS = 6
private const val BOOT_FIELD = 3
