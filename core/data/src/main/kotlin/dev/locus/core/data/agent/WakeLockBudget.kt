package dev.locus.core.data.agent

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.llm.DeviceConditions
import dev.locus.core.model.DeviceState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What [RunWakeLock] needs of the day's wake-lock time: how much is left, and a place to record what was held. A
 * stretch can be noted when it begins ([begin]), so that it still counts if the process dies before [end].
 */
interface WakeTimeAllowance {
    /**
     * Milliseconds of wake-lock time left in today's budget; 0 when it is spent. [longer] where the user let runs go past
     * it ([WakeLockBudget.LONG_BUDGET_MS]).
     */
    fun remainingMs(longer: Boolean = false): Long

    /** Records [durationMs] of wake-lock time that ended just now. */
    fun record(durationMs: Long)

    /**
     * Notes that a stretch of at most [capMs] begins now, and returns a token for [end] (null when nothing was
     * noted). If the process dies before [end], the next process counts the stretch: up to the process's death, or
     * up to [fallbackCapMs] when the time of death is unknown. Notes nothing by default.
     */
    fun begin(capMs: Long, fallbackCapMs: Long = capMs): Long? = null

    /** Records [durationMs] that ended just now for the stretch [begin] gave [token] for, and drops the note. */
    fun end(token: Long?, durationMs: Long) = record(durationMs)
}

/**
 * Where the ledger's string and the pending stretches' string are kept between process starts. [write] saves both
 * in one write, so a stretch is never both recorded and still pending.
 */
interface WakeLockLedgerStore {
    fun read(): String
    fun readPending(): String
    fun write(value: String, pending: String)
}

internal class PrefsLedgerStore(prefsProvider: () -> SharedPreferences) : WakeLockLedgerStore {
    // Opened on first use, so building the store (on the main thread, in AgentService.onCreate) touches no storage.
    private val prefs by lazy(prefsProvider)

    override fun read(): String = prefs.getString(KEY, null).orEmpty()

    override fun readPending(): String = prefs.getString(PENDING_KEY, null).orEmpty()

    override fun write(value: String, pending: String) {
        prefs.edit().putString(KEY, value).putString(PENDING_KEY, pending).apply()
    }

    private companion object {
        const val KEY = "ledger"
        const val PENDING_KEY = "pending"
    }
}

/**
 * A rolling 24-hour ledger of the wake-lock time Locus holds or causes (docs/design/stay-awake.md): the
 * `Locus:AgentRun` lock of [RunWakeLock], and the run time of every [dev.locus.core.data.tasks.TaskWorker]
 * and trigger check, since WorkManager holds a wake lock for the whole of a job.
 *
 * Each entry is one stretch ([LedgerEntry]): when it ended and how long it lasted. A stretch that began before the
 * window counts only for the part inside it, and the ledger is kept in preferences so a process that dies doesn't
 * forget the day. It stays small: a stretch that starts within a minute of the last one's end joins it (the gap isn't
 * counted, and a part that overlaps the last one counts once), so a run's re-arms and a burst of trigger checks make
 * one entry, and it holds at most [MAX_ENTRIES] entries.
 *
 * The phone's wall clock can be wrong for a while (before network time, a bad network time, a manual change), so
 * each entry's end is also kept on `SystemClock.elapsedRealtime()` with the boot count (#746). On the same boot an
 * entry's age comes from that clock, which can't jump: it counts for 24 real hours and then goes, whatever the wall
 * clock says. An entry from an earlier boot, or kept while the boot count was unknown, has only the wall clock: time
 * after now doesn't count (#710), so a clock that was days ahead doesn't hold the budget spent for days, and time more
 * than 24 hours back doesn't count. But [record] doesn't delete such an entry for that: it is kept until it lies more
 * than a week either side of now ([STALE_MS]), so a phone that starts with an old clock, or a clock set wrong for a
 * while, loses none of the day's real use once the clock is right again.
 *
 * Time is recorded when a stretch ends, which a process that is killed (low memory, force stop, a crash) never
 * reaches. So each stretch is also noted as pending when it begins ([begin]): its start on the wall clock and on
 * [elapsedRealtime], the [bootCount], and the longest it can last. [end] records it and drops the note in the same
 * write. The first time a process loads the stored ledger, every pending stretch it finds was left by a dead process
 * (this one has noted none yet: [begin] loads first). The system lets a dead process's wake locks go when it dies, so
 * each is recorded up to that process's death ([exitTimes]), or for as long as [PendingStretch.recoveredMs] allows
 * when that isn't known, and the notes are cleared.
 */
@Singleton
class WakeLockBudget(
    private val store: WakeLockLedgerStore,
    /** `Settings.Global.BOOT_COUNT`, or null when it can't be read. Read once, on first use: a process lives in one boot. */
    private val bootCount: () -> Int? = { null },
    /** `SystemClock.elapsedRealtime()`: a clock that can't jump and runs on in deep sleep, until the next boot. */
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    /**
     * When this app's earlier processes died, on the wall clock (`ApplicationExitInfo.getTimestamp`, Android 11 and
     * later; empty before). Read only when a dead process left pending stretches.
     */
    private val exitTimes: () -> List<Long> = { emptyList() },
    /** Whether a job's time counts now ([DeviceState.usesScreenOffTime]), for [counted]; always, unless given. */
    internal val device: StateFlow<DeviceState> = MutableStateFlow(DeviceState(screenOn = false)),
    private val clock: () -> Long = System::currentTimeMillis,
) : WakeTimeAllowance {
    @Inject constructor(@ApplicationContext context: Context, conditions: DeviceConditions) : this(
        PrefsLedgerStore { context.applicationContext.getSharedPreferences("wake_lock_budget", Context.MODE_PRIVATE) },
        bootCount = { Settings.Global.getInt(context.applicationContext.contentResolver, Settings.Global.BOOT_COUNT) },
        exitTimes = { processExitTimes(context.applicationContext) },
        device = conditions.state,
    )

    private val lock = Any()

    // The stored ledger is read on first use, not when this is built (that is the main thread, in
    // AgentService.onCreate); the first use is a re-arm, a job, or a reading of the total. Always under [lock].
    private var loaded: List<LedgerEntry>? = null

    // 0 until the ledger is loaded: reading [used] never touches storage (#748).
    private val usedFlow = MutableStateFlow(0L)

    private val bootNow by lazy { runCatching(bootCount).getOrNull() }

    // This process's stretches that have begun and not ended, as last written to the store. Always under [lock].
    private var pending: List<PendingStretch> = emptyList()
    private var nextId = 1L

    private var entries: List<LedgerEntry>
        get() = loaded ?: load()
        set(value) {
            loaded = value
        }

    /** The clocks now; the elapsed clock is read only when the boot is known, since it means nothing without it. */
    private fun reading(): ClockReading {
        val boot = bootNow
        val elapsed = if (boot == null) 0 else elapsedRealtime()
        return ClockReading(clock(), elapsed, boot)
    }

    /**
     * Reads the stored ledger, once per process, records the stretches a dead process left pending ([recovered]) and
     * fills [used]. The notes are taken from the store in the same write. A pending string that doesn't read is dropped.
     */
    private fun load(): List<LedgerEntry> {
        val at = reading()
        val stored = decodeLedger(store.read())
        val notes = store.readPending()
        val kept = if (notes.isEmpty()) stored else recovered(stored, decodePending(notes), at)
        loaded = kept
        if (notes.isNotEmpty()) store.write(encodeLedger(kept), encodePending(pending))
        usedFlow.value = usedIn(kept, at, at.wall)
        return kept
    }

    /**
     * [stored] with [notes] a dead process left, each recorded through the same rules as [record]: up to the first
     * death after its start when [exitTimes] knows one, otherwise as [PendingStretch.recoveredMs] bounds it.
     */
    private fun recovered(stored: List<LedgerEntry>, notes: List<PendingStretch>, at: ClockReading): List<LedgerEntry> {
        val exits = runCatching(exitTimes).getOrDefault(emptyList()).sorted()
        val recovered = notes.mapNotNull { note ->
            val ms = note.recoveredMs(at.wall, at.elapsed, at.boot, exits.firstOrNull { it >= note.startWall })
            val end = note.recoveredEnd(ms, at.wall, at.elapsed, at.boot)
            val entry = if (note.sameBoot(at.boot)) at.entry(ms, end) else LedgerEntry(end, ms)
            entry.takeIf { ms > 0 }
        }.sortedBy { it.endAt }
        return recovered.fold(keptAt(stored, at)) { list, entry -> placedIn(list, entry, at) }.takeLast(MAX_ENTRIES)
    }

    /**
     * Wake-lock time used in the last 24 hours, as of the last load, [record] or [refresh]; 0 until the ledger is
     * loaded. Reading it touches no storage. For the Diagnostics row, which calls [refresh] off the main thread.
     */
    val used: StateFlow<Long> = usedFlow.asStateFlow()

    /**
     * Adds [durationMs] of wake-lock time that ended at [endAtMs] (epoch milliseconds), and rewrites the ledger as it
     * stands at the current clocks ([keptAt]).
     */
    fun record(durationMs: Long, endAtMs: Long) {
        if (durationMs <= 0) return
        synchronized(lock) {
            val at = reading()
            entries = mergedWith(keptAt(entries, at), at.entry(durationMs, endAtMs), at).takeLast(MAX_ENTRIES)
            store.write(encodeLedger(entries), encodePending(pending))
            usedFlow.value = usedIn(entries, at, at.wall)
        }
    }

    /**
     * Notes in the store that a stretch of at most [capMs] begins now, and returns its token for [end]. The stored
     * ledger is loaded first, so the stretches a dead process left are recovered before this one is written.
     */
    override fun begin(capMs: Long, fallbackCapMs: Long): Long? {
        if (capMs <= 0) return null
        synchronized(lock) {
            val kept = entries
            val at = reading()
            val stretch = PendingStretch(nextId++, at.wall, at.elapsed, at.boot, capMs, fallbackCapMs.coerceIn(1, capMs))
            pending = pending + stretch
            store.write(encodeLedger(kept), encodePending(pending))
            return stretch.id
        }
    }

    /** Records [durationMs] that ended now for the stretch [begin] gave [token] for, dropping its note in the same write. */
    override fun end(token: Long?, durationMs: Long) {
        synchronized(lock) {
            val wasPending = pending.any { it.id == token }
            pending = pending.filterNot { it.id == token }
            when {
                durationMs > 0 -> record(durationMs, clock())
                wasPending -> store.write(encodeLedger(entries), encodePending(pending))
            }
        }
    }

    /** Wake-lock time used in the 24 hours up to [now], leaving out any time after [now]. Changes nothing stored. */
    fun usedMs(now: Long): Long = synchronized(lock) { usedIn(entries, reading(), now) }

    /** What is left of [DAILY_BUDGET_MS] at [now]. */
    fun remainingMs(now: Long): Long = (DAILY_BUDGET_MS - usedMs(now)).coerceAtLeast(0)

    override fun remainingMs(longer: Boolean): Long =
        if (longer) (LONG_BUDGET_MS - usedMs(clock())).coerceAtLeast(0) else remainingMs(clock())

    override fun record(durationMs: Long) = record(durationMs, clock())

    /**
     * Works the total out again at the current time, loading the ledger if this is its first use (so call it off the
     * main thread): old entries have left the window since the last [record], or the clock moved. Changes nothing stored.
     */
    fun refresh() {
        synchronized(lock) { usedFlow.value = usedMs(clock()) }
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

        /**
         * The most in 24 hours where the user let runs go on past [DAILY_BUDGET_MS]: six hours, those 90 minutes
         * included. Past two hours Android vitals counts the day as excessive however long it gets, so this limit is for
         * the battery, and for a run that never ends. Six hours in 24 is what Android itself gives an app's long
         * background work: "The system permits dataSync and mediaProcessing foreground services to run for a total of 6
         * hours in a 24-hour period" (https://developer.android.com/develop/background-work/services/fgs/timeout).
         */
        const val LONG_BUDGET_MS = 6 * 60 * 60 * 1000L

        /**
         * The longest a [dev.locus.core.data.tasks.TaskWorker] run or a trigger check can hold its job's wake lock:
         * ten minutes. "A ListenableWorker is given a maximum of ten minutes to finish its execution", after which it
         * is stopped (developer.android.com/reference/kotlin/androidx/work/ListenableWorker); JobScheduler, which
         * runs WorkManager's jobs, gives regular jobs 10 minutes, and from Android 12 "jobs will still be stopped
         * after 10 minutes if the system is busy or needs the resources, but if not, jobs may continue running
         * longer" (developer.android.com/reference/android/app/job/JobScheduler). Neither worker calls
         * `setForeground` or is expedited, so neither gets longer. It bounds what a dead process's job is counted
         * for, also when its death isn't known; on Android 12 and later a job that ran past it is undercounted.
         */
        const val JOB_CAP_MS = 10 * 60 * 1000L

        private const val MAX_ENTRIES = 1000

        // Trigger checks run every 15 minutes per task and don't merge (more than a minute apart): 96 a day each.
        // Anchored entries go after 24 hours, so on one boot 1000 entries cover ten tasks' checks and the runs on top
        // of them. Wall-only entries (from an earlier boot, or with the boot count unknown) are kept up to a week
        // ([STALE_MS]): after a reboot, ten tasks' checks of the days before fill the 1000, and the oldest go first.
        // That only drops days-old time, which the 24-hour total doesn't count with a right clock.
    }
}

/** When this app's earlier processes died (wall clock), from `ApplicationExitInfo`; empty before Android 11. */
private fun processExitTimes(context: Context): List<Long> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
    return runCatching {
        context.getSystemService(ActivityManager::class.java)
            ?.getHistoricalProcessExitReasons(context.packageName, 0, EXITS_READ)?.map { it.timestamp }
    }.getOrNull().orEmpty()
}

/** Exit records read: Android keeps a few per app, and a dead process's notes match the newest ones. */
private const val EXITS_READ = 16

/**
 * Runs a job's [block] with its time in the day's budget, also when it fails or is stopped: the time with the screen off on
 * battery, as for the run lock, so a night of tasks on the charger leaves the day as it was.
 */
internal suspend fun <T> WakeLockBudget.counted(block: suspend () -> T): T = coroutineScope {
    // Undispatched, so the first stretch is noted before the block starts.
    val meter = launch(start = CoroutineStart.UNDISPATCHED) {
        while (true) {
            device.first { it.usesScreenOffTime }
            countWhileItLasts()
        }
    }
    try {
        block()
    } finally {
        meter.cancel()
    }
}

/** One stretch of a job's time that counts, until the screen goes on, the phone is plugged in or the job ends. */
private suspend fun WakeLockBudget.countWhileItLasts() {
    // Noted as pending first, so a job whose process is killed still counts, for up to WakeLockBudget.JOB_CAP_MS.
    val pending = runCatching { begin(WakeLockBudget.JOB_CAP_MS) }.getOrNull()
    // The duration comes from a clock that can't jump; only the end is wall-clock, for the ledger's window.
    val startedAt = SystemClock.elapsedRealtime()
    try {
        device.first { !it.usesScreenOffTime }
    } finally {
        runCatching { end(pending, SystemClock.elapsedRealtime() - startedAt) }
    }
}
