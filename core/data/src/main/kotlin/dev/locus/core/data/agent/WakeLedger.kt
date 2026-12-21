package dev.locus.core.data.agent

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
 * The entries worth keeping at [at], each [ClockReading.rebased]. An entry this boot anchors has a known age: it
 * goes once it ended 24 hours ago, and loses any part after now (it can only lie ahead if it was recorded so). Any
 * other entry's age is only known from the wall clock, which may be wrong now (before network time, a bad network
 * time, a manual change) or may have been wrong when it was recorded, so it is kept, all of it, until it lies more
 * than [STALE_MS] either side of now (#746): a clock that is put right counts it again.
 */
internal fun keptAt(entries: List<LedgerEntry>, at: ClockReading): List<LedgerEntry> = entries.map(at::rebased).mapNotNull { entry ->
    when {
        at.anchors(entry) -> entry.upTo(at.wall)?.takeIf { it.endAt > at.wall - WakeLockBudget.WINDOW_MS }
        entry.endAt < at.wall - STALE_MS || entry.startAt > at.wall + STALE_MS -> null
        else -> entry
    }
}

/**
 * [entries] (already [keptAt] [at]) with [entry] added. It joins the last entry when both are on the same clock
 * (both anchored on this boot, or both wall-only) and it starts no later than [MERGE_GAP_MS] after that one's end and
 * doesn't end before its start (the re-arms of one run, a burst of trigger checks, a job during a run). Only the part
 * of it outside the last entry is added (#748): a job that ran while the run lock was held counts once, and a stretch
 * that starts after the last one's end adds all of it, without the gap.
 */
internal fun mergedWith(entries: List<LedgerEntry>, entry: LedgerEntry, at: ClockReading): List<LedgerEntry> {
    val last = entries.lastOrNull()
    val joins = last != null && at.anchors(last) == at.anchors(entry) &&
        entry.startAt <= last.endAt + MERGE_GAP_MS && entry.endAt >= last.startAt
    if (last == null || !joins) return entries + entry
    val overlap = (minOf(entry.endAt, last.endAt) - maxOf(entry.startAt, last.startAt)).coerceAtLeast(0)
    val later = if (entry.endAt >= last.endAt) entry else last
    return entries.dropLast(1) + later.copy(durationMs = last.durationMs + entry.durationMs - overlap)
}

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

/** Stretches this close together are kept as one entry, which keeps the ledger to a few dozen entries a day. */
private const val MERGE_GAP_MS = 60_000L

/** How far either side of now a wall-only entry may lie before it is dropped as stale (#746): a week. */
internal const val STALE_MS = 7 * 24 * 60 * 60 * 1000L

private const val ANCHORED_FIELDS = 4
