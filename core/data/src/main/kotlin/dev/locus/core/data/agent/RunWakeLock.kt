package dev.locus.core.data.agent

import android.content.Context
import android.os.PowerManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

/** A partial wake lock: [acquire] (re)arms it for [acquire]'s timeout, [release] lets the CPU sleep. */
interface WakeLockHandle {
    fun acquire(timeoutMs: Long)
    fun release()
}

/**
 * Keeps the CPU awake while a run works with the screen off (docs/design/stay-awake.md). A foreground
 * service keeps the process alive but doesn't stop the phone from suspending its CPU; Android's guidance
 * is a partial wake lock held from that foreground service, for as short a time as possible.
 *
 * The lock is held only while [holdWhile]'s flow says a run needs the CPU, and always with a timeout: it
 * is armed for [timeoutMs] and re-armed every [refreshMs], each time only if [holdWhile]'s `stillNeeded`
 * (worked out afresh, not the flow's last value) agrees. One stretch of holding stops being re-armed
 * once another arm would pass [maxHoldMs], whatever the flow says, so a run that never says "done" can't
 * keep the phone awake for hours. It is released the moment the flow says no, when the collecting
 * coroutine is cancelled (the service ends) and when the flow fails.
 *
 * The day's total is capped too: Android vitals counts all partial wake locks added together, "2 or more
 * hours in a 24-hour period" as excessive (https://developer.android.com/google/play/vitals/excessive-wakelock).
 * Each arm needs time left in [budget] and is clamped to it (`min(timeoutMs, remaining)`), so the lock can't
 * run past the budget; the time it was actually held is recorded at the next re-arm, release or end. Each arm is
 * also noted in [budget] as pending when it is taken ([WakeTimeAllowance.begin]), so an arm whose process is killed
 * before that still counts. A process that dies takes its wake locks with it, so the arm lasted until the death at
 * most, and never past its timeout; when the time of death is unknown, at most [refreshMs] and [SETTLE_SLACK_MS],
 * since a live process settles every arm within its refresh. When the
 * budget is spent the run goes on in the foreground service without the lock, as after [maxHoldMs], and
 * [onBudgetSpent] says so (true while a run needs the CPU and the budget has none left, false after).
 */
class RunWakeLock(
    private val handle: WakeLockHandle,
    private val timeoutMs: Long = TIMEOUT_MS,
    private val refreshMs: Long = REFRESH_MS,
    private val maxHoldMs: Long = MAX_HOLD_MS,
    private val budget: WakeTimeAllowance = Unlimited,
    /** Less than this left in the budget counts as spent: arming for a few milliseconds would only spin. */
    private val minArmMs: Long = MIN_ARM_MS,
    /** Milliseconds from a clock that only goes forward, to measure how long the lock was held. */
    private val elapsedMs: () -> Long = { System.nanoTime() / NANOS_PER_MS },
    /** The lock was armed for its full [timeoutMs]: the budget really has time again, not just the seconds that trickle back as entries age. */
    private val onBudgetRoom: () -> Unit = {},
    private val onBudgetSpent: (Boolean) -> Unit = {},
) {
    private var spent = false

    suspend fun holdWhile(needed: Flow<Boolean>, stillNeeded: () -> Boolean = { true }) {
        try {
            needed.distinctUntilChanged().collectLatest { on -> if (on) hold(stillNeeded) }
        } finally {
            setSpent(false)
        }
    }

    private fun setSpent(value: Boolean) {
        if (spent == value) return
        spent = value
        runCatching { onBudgetSpent(value) }
    }

    /**
     * One stretch of need. Before each arm the need is checked afresh: while it's gone the lock is let go
     * (and taken again if it comes back), and once [maxHoldMs] of holding is used up, or the day's budget,
     * it isn't armed again until the flow says no and then yes (the budget: until it has time left).
     */
    private suspend fun hold(stillNeeded: () -> Boolean) {
        // When the lock was last armed, for how long at most (its timeout) and its pending note in the budget, or
        // null while it isn't held.
        var armedAt: Long? = null
        var armedFor = 0L
        var token: Long? = null
        fun settle() {
            // A note whose lock wasn't taken (acquire threw) is dropped with no time.
            val at = armedAt
            if (at != null || token != null) runCatching { budget.end(token, at?.let { (elapsedMs() - it).coerceIn(0, armedFor) } ?: 0) }
            armedAt = null
            token = null
        }
        try {
            var held = 0L
            while (true) {
                settle()
                var pause = refreshMs
                val needed = stillNeeded()
                val remaining = budget.remainingMs()
                val armable = remaining >= minArmMs
                if (held + timeoutMs <= maxHoldMs && needed && armable) {
                    val timeout = minOf(timeoutMs, remaining)
                    // Noted before the lock is taken, so a process killed right after taking it still counts it.
                    token = runCatching { budget.begin(timeout, minOf(timeout, refreshMs + SETTLE_SLACK_MS)) }.getOrNull()
                    handle.acquire(timeout)
                    armedAt = elapsedMs()
                    armedFor = timeout
                    // Looks again when a clamped lock runs out, to say the budget is spent.
                    pause = minOf(refreshMs, timeout)
                    // Counts what was actually armed, so a clamped arm doesn't use up the stretch early.
                    held += pause
                    setSpent(false)
                    if (remaining >= timeoutMs) runCatching { onBudgetRoom() }
                } else {
                    runCatching { handle.release() }
                    setSpent(needed && !armable && held + timeoutMs <= maxHoldMs)
                }
                delay(pause)
            }
        } finally {
            settle()
            runCatching { handle.release() }
            setSpent(false)
        }
    }

    companion object {
        /** Ten minutes: the most one forgotten refresh can cost. */
        const val TIMEOUT_MS = 10 * 60 * 1000L

        /** Re-armed well before it would run out. */
        const val REFRESH_MS = 4 * 60 * 1000L

        /**
         * Thirty seconds: how late past [refreshMs] a live process may settle an arm (a busy main thread). A pending
         * arm whose process died at an unknown time is counted for at most the refresh and this.
         */
        const val SETTLE_SLACK_MS = 30_000L

        /**
         * One stretch of holding: an hour. Android vitals counts partial wake locks held two hours or more
         * in a day as excessive, foreground service or not (docs/design/stay-awake.md).
         */
        const val MAX_HOLD_MS = 60 * 60 * 1000L

        /**
         * The least budget worth arming for: thirty seconds. An entry that began before the 24-hour window frees
         * its time a millisecond at a time as it ages, and arming (and recording) for each of those would spin.
         */
        const val MIN_ARM_MS = 30_000L

        private const val NANOS_PER_MS = 1_000_000L

        /** No daily budget: the default, for callers and tests that don't track one. */
        private val Unlimited = object : WakeTimeAllowance {
            override fun remainingMs(): Long = Long.MAX_VALUE
            override fun record(durationMs: Long) = Unit
            override fun begin(capMs: Long, fallbackCapMs: Long): Long? = null
            override fun end(token: Long?, durationMs: Long) = Unit
        }
    }
}

/**
 * Whether the running work needs the CPU now. A coding agent's turn always does (Locus can't see inside
 * it). For Locus's own work, a chat counts as working when its own turn runs and doesn't wait on the user
 * (an approval, a question or a budget pause), or when more of its helpers run than wait on the user
 * (a helper's approval or question carries its origin). When everything waits on the user nothing
 * happens until they answer, and the phone may sleep. Work that shows in no chat (a summary starting)
 * counts as working.
 *
 * A scheduled task's run ([RunState.scheduled]) never counts (#748): it runs inside its WorkManager job, which holds
 * its own wake lock, and its time goes in the budget from its worker. Its own job isn't in [activeCount] (a quiet
 * slot), but its helpers are, so [scheduledHelpers] (theirs, counted as [activeCount] counts them:
 * [AgentRunner.scheduledHelpersActive]) are taken off before "work that shows in no chat" is decided. Not
 * [RunState.helpers], which is updated later, from the helpers' states, and would leave a helper that is starting or
 * ending in [activeCount] alone for a moment.
 */
internal fun runNeedsCpu(activeCount: Int, externalActive: Int, states: Collection<RunState>, scheduledHelpers: Int = 0): Boolean {
    val own = states.filterNot { it.scheduled }
    val ownActive = activeCount - scheduledHelpers
    return when {
        externalActive > 0 -> true
        ownActive <= 0 -> false
        own.none { it.running || it.helpers > 0 } -> true
        else -> own.any(::working)
    }
}

private fun working(s: RunState): Boolean {
    val ownWaits = s.approvals.any { it.origin == null } || s.questions.any { it.origin == null } || s.budgetPause != null
    val helpersWaiting = (s.approvals.mapNotNull { it.origin } + s.questions.mapNotNull { it.origin }).map { it.agentId }.toSet().size
    return (s.running && !ownWaits) || s.helpers > helpersWaiting
}

/** The platform's partial wake lock, not reference-counted, so each [acquire] re-arms one timeout. */
internal class AndroidWakeLock(context: Context) : WakeLockHandle {
    // A fixed tag (Android's naming advice: no ids, nothing obfuscated).
    private val lock = context.getSystemService(PowerManager::class.java)
        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Locus:AgentRun")
        ?.apply { setReferenceCounted(false) }

    override fun acquire(timeoutMs: Long) {
        lock?.acquire(timeoutMs)
    }

    override fun release() {
        if (lock?.isHeld == true) lock.release()
    }
}
