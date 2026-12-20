package dev.locus.core.data.agent

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** What [RunWakeLock] needs of the day's wake-lock time: how much is left, and a place to record what was held. */
interface WakeTimeAllowance {
    /** Milliseconds of wake-lock time left in today's budget; 0 when it is spent. */
    fun remainingMs(): Long

    /** Records [durationMs] of wake-lock time that ended just now. */
    fun record(durationMs: Long)
}

/** Where the ledger's one string is kept between process starts. */
interface WakeLockLedgerStore {
    fun read(): String
    fun write(value: String)
}

internal class PrefsLedgerStore(prefsProvider: () -> SharedPreferences) : WakeLockLedgerStore {
    // Opened on first use, so building the store (on the main thread, in AgentService.onCreate) touches no storage.
    private val prefs by lazy(prefsProvider)

    override fun read(): String = prefs.getString(KEY, null).orEmpty()

    override fun write(value: String) {
        prefs.edit().putString(KEY, value).apply()
    }

    private companion object {
        const val KEY = "ledger"
    }
}

/**
 * A rolling 24-hour ledger of the wake-lock time Locus holds or causes (docs/design/stay-awake.md): the
 * `Locus:AgentRun` lock of [RunWakeLock], and the run time of every [dev.locus.core.data.tasks.TaskWorker]
 * and trigger check, since WorkManager holds a wake lock for the whole of a job.
 *
 * Each entry is one stretch: when it ended and how long it lasted. Entries that ended more than 24 hours
 * ago are dropped, a stretch that began before the window counts only for the part inside it, and the
 * ledger is kept in preferences so a process that dies doesn't forget the day. It stays small: a stretch
 * that starts within a minute of the last one's end joins it (the gap isn't counted), so a run's re-arms and a
 * burst of trigger checks make one entry, and it holds at most [MAX_ENTRIES] entries.
 *
 * Time that lies in the future never counts (#710). After the clock is put back (network time, a manual change),
 * the total leaves out the part of any stretch after now, so a clock that was days ahead doesn't hold the budget
 * spent for days. Reading the total only ignores that time: the stored ledger is left as it is, so a phone that
 * starts with an old clock (before network time) or a clock set back for a moment loses none of the day's real use
 * once the clock is right again. Only [record] rewrites the ledger, at the current clock: a stretch that ends after
 * now is cut to end now and one that began after now is dropped. It runs at each re-arm of a run and after every
 * job, so time recorded under a wrong clock goes away with the next use.
 */
@Singleton
class WakeLockBudget(
    private val store: WakeLockLedgerStore,
    private val clock: () -> Long = System::currentTimeMillis,
) : WakeTimeAllowance {
    @Inject constructor(@ApplicationContext context: Context) : this(
        PrefsLedgerStore { context.applicationContext.getSharedPreferences("wake_lock_budget", Context.MODE_PRIVATE) },
    )

    private val lock = Any()

    // The stored ledger is read on first use, not when this is built (that is the main thread, in
    // AgentService.onCreate); the first use is a re-arm, a job or a reading of [used]. Always under [lock].
    private var loaded: List<Entry>? = null
    private var usedFlow: MutableStateFlow<Long>? = null

    private var entries: List<Entry>
        get() = loaded ?: decode(store.read()).also { loaded = it }
        set(value) {
            loaded = value
        }

    private fun usedState(): MutableStateFlow<Long> = synchronized(lock) {
        usedFlow ?: MutableStateFlow(usedMs(clock())).also { usedFlow = it }
    }

    /** Wake-lock time used in the last 24 hours, as of the last [record] (and [refresh]). For the Diagnostics row. */
    val used: StateFlow<Long>
        get() = usedState().asStateFlow()

    /**
     * Adds [durationMs] of wake-lock time that ended at [endAtMs] (epoch milliseconds), and rewrites the ledger as it
     * stands at the current clock: what left the window and the time after now go (an [endAtMs] after now included,
     * at the next record).
     */
    fun record(durationMs: Long, endAtMs: Long) {
        if (durationMs <= 0) return
        synchronized(lock) {
            val now = clock()
            val kept = pruned(now)
            val last = kept.lastOrNull()
            // A stretch that starts within [MERGE_GAP_MS] of the last one's end (the re-arms of one run, a burst of
            // trigger checks) joins it: the new end, and the two durations without the gap between them.
            entries = if (last != null && endAtMs - durationMs <= last.endAt + MERGE_GAP_MS) {
                kept.dropLast(1) + Entry(maxOf(endAtMs, last.endAt), last.durationMs + durationMs)
            } else {
                kept + Entry(endAtMs, durationMs)
            }
            entries = entries.takeLast(MAX_ENTRIES)
            store.write(encode(entries))
            usedState().value = usedMs(now)
        }
    }

    /** Wake-lock time used in the 24 hours up to [now], leaving out any time after [now]. Changes nothing stored. */
    fun usedMs(now: Long): Long = synchronized(lock) {
        val from = now - WINDOW_MS
        entries.mapNotNull { it.upTo(now) }.sumOf { (it.durationMs.coerceAtMost(it.endAt - from)).coerceAtLeast(0) }
    }

    /** What is left of [DAILY_BUDGET_MS] at [now]. */
    fun remainingMs(now: Long): Long = (DAILY_BUDGET_MS - usedMs(now)).coerceAtLeast(0)

    override fun remainingMs(): Long = remainingMs(clock())

    override fun record(durationMs: Long) = record(durationMs, clock())

    /**
     * Works the total out again at the current time: old entries have left the window since the last [record], or the
     * clock moved. Changes nothing stored.
     */
    fun refresh() {
        synchronized(lock) { usedState().value = usedMs(clock()) }
    }

    /** The entries at [now]: without what left the window, and with no time after [now] (a clock that was put back). */
    private fun pruned(now: Long): List<Entry> = entries.mapNotNull { it.upTo(now) }.filter { it.endAt > now - WINDOW_MS }

    private data class Entry(val endAt: Long, val durationMs: Long) {
        /** This stretch without the part after [now]: as it was if it ended by then, none if it began after. */
        fun upTo(now: Long): Entry? = when {
            endAt <= now -> this
            endAt - durationMs >= now -> null
            else -> Entry(now, now - (endAt - durationMs))
        }
    }

    companion object {
        /** The window the ledger sums over. */
        const val WINDOW_MS = 24 * 60 * 60 * 1000L

        /**
         * What Locus lets itself record in 24 hours: 90 minutes. Android vitals reports partial wake lock use as
         * excessive "when all of the partial wake locks, added together, run for 2 or more hours in a 24-hour
         * period", counted only "if the wake lock is held when the app is in the background or is running a
         * foreground service", and "currently, Android vitals exempts wake locks created by audio, location,
         * and JobScheduler user-initiated APIs"
         * (https://developer.android.com/google/play/vitals/excessive-wakelock). It is a core vital: more than
         * 5 % of sessions over 28 days is bad behaviour, with Play visibility affected from 1 March 2026
         * (https://developer.android.com/blog/posts/raising-the-bar-on-battery-performance-excessive-partial-wake-locks-metric-is-now-out-of-beta).
         * Ninety minutes for what Locus records leaves 30 minutes of headroom for job wake locks it doesn't
         * count: downloads, backups and update checks.
         *
         * WorkManager's workers "acquire wake locks while executing tasks in the background. The wake locks are
         * attributed to the app that created the workers", and only user-initiated jobs are exempt
         * (https://developer.android.com/develop/background-work/background-tasks/awake/wakelock/identify-wls),
         * so scheduled and event-triggered runs count like the run lock does.
         */
        const val DAILY_BUDGET_MS = 90 * 60 * 1000L

        private const val MAX_ENTRIES = 1000

        // Trigger checks run every 15 minutes per task and don't merge (more than a minute apart): 96 a day each,
        // so 1000 entries cover ten tasks' checks and the runs on top of them.

        /** Stretches this close together are kept as one entry, which keeps the ledger to a few dozen entries a day. */
        private const val MERGE_GAP_MS = 60_000L

        private fun encode(entries: List<Entry>): String = entries.joinToString(";") { "${it.endAt}:${it.durationMs}" }

        private fun decode(text: String): List<Entry> = text.split(';').mapNotNull { part ->
            val (end, duration) = part.split(':').takeIf { it.size == 2 } ?: return@mapNotNull null
            val endAt = end.toLongOrNull() ?: return@mapNotNull null
            val ms = duration.toLongOrNull() ?: return@mapNotNull null
            Entry(endAt, ms).takeIf { ms > 0 }
        }
    }
}
