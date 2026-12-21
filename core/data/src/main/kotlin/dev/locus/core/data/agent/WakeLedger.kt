package dev.locus.core.data.agent

import kotlin.math.abs

/**
 * One stretch in [WakeLockBudget]'s ledger: when it ended on the wall clock ([endAt], epoch milliseconds) and how
 * long it lasted. [endElapsed] and [bootCount] are its end on `SystemClock.elapsedRealtime()` and the boot that clock
 * belongs to (#746). Both are null for a wall-only entry: one stored before #746, or while the boot count couldn't be
 * read.
 */
internal data class LedgerEntry(
    val endAt: Long,
    val durationMs: Long,
    val endElapsed: Long? = null,
    val bootCount: Int? = null,
) {
    val startAt: Long get() = endAt - durationMs

    /** This stretch without the part after [now]: as it was if it ended by then, none if it began after. */
    fun upTo(now: Long): LedgerEntry? = when {
        endAt <= now -> this
        startAt >= now -> null
        else -> LedgerEntry(now, now - startAt, endElapsed?.let { it - (endAt - now) }, bootCount)
    }
}

/**
 * The clocks at one moment: the wall clock, the elapsed clock and the boot count (null when unknown; [elapsed] is
 * then not read and means nothing).
 */
internal data class ClockReading(val wall: Long, val elapsed: Long, val boot: Int?) {
    /** Whether [entry]'s end is known on this boot's elapsed clock: its age then doesn't depend on the wall clock. */
    fun anchors(entry: LedgerEntry): Boolean = boot != null && entry.bootCount == boot && entry.endElapsed != null

    /**
     * [entry] with its end on the wall clock as it reads now: for an entry this boot [anchors], as long before [wall]
     * as the elapsed clock says it ended, whatever the wall clock did since; any other entry as it is.
     */
    fun rebased(entry: LedgerEntry): LedgerEntry =
        entry.endElapsed?.takeIf { anchors(entry) }?.let { entry.copy(endAt = wall - (elapsed - it)) } ?: entry

    /** A stretch of [durationMs] that ended at [endAt] on the wall clock, anchored on this boot when it is known. */
    fun entry(durationMs: Long, endAt: Long): LedgerEntry =
        if (boot == null) LedgerEntry(endAt, durationMs) else LedgerEntry(endAt, durationMs, elapsed + (endAt - wall), boot)
}

/** The ledger's time in the 24 hours up to [now] (wall clock), leaving out any time after [now]. */
internal fun usedIn(entries: List<LedgerEntry>, at: ClockReading, now: Long): Long {
    val from = now - WakeLockBudget.WINDOW_MS
    return entries.map(at::rebased).mapNotNull { it.upTo(now) }.sumOf { it.durationMs.coerceAtMost(it.endAt - from).coerceAtLeast(0) }
}

/**
 * The entries worth keeping at [at], each as it was recorded: its wall-clock end is the clock's reading then, and
 * is only [ClockReading.rebased] to work out its age, so a clock that is wrong now changes none of them (#746). An
 * entry this boot anchors has a known age: it goes once it ended 24 hours ago, and loses any part after now (it can
 * only lie ahead if it was recorded so). Any other entry's age is only known from the wall clock, which may be wrong
 * now (before network time, a bad network time, a manual change) or may have been wrong when it was recorded, so it
 * is kept, all of it, until it lies more than [STALE_MS] either side of now: a clock that is put right counts it again.
 */
internal fun keptAt(entries: List<LedgerEntry>, at: ClockReading): List<LedgerEntry> = entries.mapNotNull { entry ->
    val seen = at.rebased(entry)
    when {
        at.anchors(entry) -> seen.upTo(at.wall)?.takeIf { it.endAt > at.wall - WakeLockBudget.WINDOW_MS }?.let { cut ->
            val after = seen.endAt - cut.endAt
            LedgerEntry(entry.endAt - after, cut.durationMs, entry.endElapsed?.minus(after), entry.bootCount)
        }
        entry.endAt < at.wall - STALE_MS || entry.startAt > at.wall + STALE_MS -> null
        else -> entry
    }
}

/** [entries] (already [keptAt] [at]) with [entry], which ends now or about now, joined to the last one ([joined]) or added. */
internal fun mergedWith(entries: List<LedgerEntry>, entry: LedgerEntry, at: ClockReading): List<LedgerEntry> {
    val last = entries.lastOrNull() ?: return listOf(entry)
    return joined(last, entry, at)?.let { entries.dropLast(1) + it } ?: (entries + entry)
}

/**
 * [entries] (already [keptAt] [at]) with [entry] put in its place by end ([ClockReading.rebased]), joined to the
 * entries next to it when they can be ([joined]). For a stretch a dead process left, which may end before entries
 * recorded since.
 */
internal fun placedIn(entries: List<LedgerEntry>, entry: LedgerEntry, at: ClockReading): List<LedgerEntry> {
    val end = at.rebased(entry).endAt
    val i = entries.indexOfFirst { at.rebased(it).endAt > end }.let { if (it < 0) entries.size else it }
    val list = joinedAt(entries.take(i) + entry + entries.drop(i), i, at)
    return if (i > 0) joinedAt(list, i - 1, at) else list
}

private fun joinedAt(list: List<LedgerEntry>, i: Int, at: ClockReading): List<LedgerEntry> {
    val next = list.getOrNull(i + 1) ?: return list
    return joined(list[i], next, at)?.let { list.take(i) + it + list.drop(i + 2) } ?: list
}

/**
 * [a] and [b] as one entry, or null when they stay apart. They join when both are on the same clock and they overlap
 * or lie no more than [MERGE_GAP_MS] apart (the re-arms of one run, a burst of trigger checks, a job during a run).
 * Both anchored on this boot is the same clock only if the wall clock read the same at both, within
 * [CLOCK_JUMP_MS]: the joined entry keeps one recorded wall-clock end, and an entry recorded under a right clock must
 * not take one a wrong clock gave the other (#746). Both wall-only is the same clock too. The time they share counts
 * once (#748), and the gap between them not at all. Worked out as the clocks place them now.
 */
private fun joined(a: LedgerEntry, b: LedgerEntry, at: ClockReading): LedgerEntry? {
    val sameClock = if (at.anchors(a) && at.anchors(b)) abs(a.wallOffset() - b.wallOffset()) <= CLOCK_JUMP_MS else !at.anchors(a) && !at.anchors(b)
    val ra = at.rebased(a)
    val rb = at.rebased(b)
    val overlap = minOf(ra.endAt, rb.endAt) - maxOf(ra.startAt, rb.startAt)
    if (!sameClock || overlap < -MERGE_GAP_MS) return null
    val later = if (rb.endAt >= ra.endAt) b else a
    return later.copy(durationMs = a.durationMs + b.durationMs - overlap.coerceAtLeast(0))
}

/** The wall clock less the elapsed clock when an anchored entry was recorded: it moves only when the wall clock jumps. */
private fun LedgerEntry.wallOffset(): Long = endAt - (endElapsed ?: 0)

/** Wall-only entries are written `end:duration`, as before #746; anchored ones `end:duration:elapsedEnd:boot`. */
internal fun encodeLedger(entries: List<LedgerEntry>): String = entries.joinToString(";") {
    if (it.endElapsed == null || it.bootCount == null) "${it.endAt}:${it.durationMs}" else "${it.endAt}:${it.durationMs}:${it.endElapsed}:${it.bootCount}"
}

/** The entries in [text]; a part that doesn't read as one, or lasted no time, is dropped. */
internal fun decodeLedger(text: String): List<LedgerEntry> = text.split(';').mapNotNull { part ->
    val fields = part.split(':').takeIf { it.size == 2 || it.size == ANCHORED_FIELDS } ?: return@mapNotNull null
    val numbers = fields.map { it.toLongOrNull() ?: return@mapNotNull null }
    val (end, duration) = numbers
    val boot = numbers.getOrNull(ANCHORED_FIELDS - 1)?.let { b -> b.toInt().takeIf { it.toLong() == b } ?: return@mapNotNull null }
    LedgerEntry(end, duration, numbers.getOrNull(2), boot).takeIf { duration > 0 }
}

/** How far the wall clock may have moved between two anchored entries that still join: ten minutes. */
private const val CLOCK_JUMP_MS = 10 * 60 * 1000L

/** Stretches this close together are kept as one entry, which keeps the ledger to a few dozen entries a day. */
private const val MERGE_GAP_MS = 60_000L

/** How far either side of now a wall-only entry may lie before it is dropped as stale (#746): a week. */
internal const val STALE_MS = 7 * 24 * 60 * 60 * 1000L

private const val ANCHORED_FIELDS = 4
