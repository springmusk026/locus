package dev.locus.core.data.agent

import android.content.Context
import android.os.PowerManager
import androidx.annotation.StringRes
import dev.locus.core.data.R
import dev.locus.core.model.AwakeTime
import dev.locus.core.model.DeviceState
import dev.locus.core.model.PowerPolicy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** A partial wake lock: [acquire] (re)arms it for [acquire]'s timeout, [release] lets the CPU sleep. */
interface WakeLockHandle {
    fun acquire(timeoutMs: Long)
    fun release()
}

/** Why the lock isn't held with the screen off though a run needs it; [text] says it, in a chat and in [ScreenOffNotice]. */
enum class WakeStop(@param:StringRes val text: Int) {
    /** The usual limit: the user can let this run go on. */
    LIMIT(R.string.data_notif_screen_off_limit),

    /** The longer limit the user allowed, or the charger's: nothing more to offer. */
    LONG_LIMIT(R.string.data_notif_screen_off_long_limit),

    /** The phone is hot, in battery saver or low on battery: allowing longer gives nothing now. */
    PHONE(R.string.data_notif_screen_off_phone),
}

/**
 * What the lock goes by: the time a run may have with the screen off ([PowerPolicy.awakeTime]), whether the user could still
 * get more by allowing it ([canAllow]), whether the screen is on, and whether holding takes from the day ([counts]; not on
 * the charger, also where the phone is too hot for more than the usual limit).
 */
data class WakeTerms(
    val time: AwakeTime = AwakeTime.DAILY,
    val canAllow: Boolean = true,
    val screenOn: Boolean = false,
    val counts: Boolean = !screenOn,
) {
    constructor(state: DeviceState, allowed: Boolean) : this(
        PowerPolicy.awakeTime(state, allowed),
        canAllow = !allowed && PowerPolicy.awakeTime(state, allowed = true) != AwakeTime.DAILY,
        screenOn = state.screenOn,
        counts = state.usesScreenOffTime,
    )

    /** What a used-up limit means under these terms. */
    val stop: WakeStop
        get() = when {
            time != AwakeTime.DAILY -> WakeStop.LONG_LIMIT
            canAllow -> WakeStop.LIMIT
            else -> WakeStop.PHONE
        }

    /** A new stretch begins when these follow [last]: another kind of time, or the screen went off again. */
    fun startsAfresh(last: WakeTerms): Boolean = time != last.time || (last.screenOn && !screenOn)
}

/**
 * Keeps the CPU awake while a run works with the screen off (docs/design/stay-awake.md). A foreground
 * service keeps the process alive but doesn't stop the phone from suspending its CPU; Android's guidance
 * is a partial wake lock held from that foreground service, for as short a time as possible.
 *
 * The lock is held only while [holdWhile]'s flow says a run needs the CPU, and always with a timeout: it
 * is armed for [timeoutMs] and re-armed every [refreshMs], each time only if [holdWhile]'s `stillNeeded`
 * (worked out afresh, not the flow's last value) agrees. It is released the moment the flow says no, when the
 * collecting coroutine is cancelled (the service ends) and when the flow fails.
 *
 * How long it may be held with the screen off is [terms]' ([WakeTerms], [AwakeTime]), in two ways:
 * - One stretch of holding ends at [maxHold], whatever the flow says, so a run that never says "done" can't keep the phone
 *   awake for good. A stretch ends when the need does, when the screen goes off
 *   again (someone was there), and when [AwakeTime] changes.
 * - On battery the day's total has a limit ([budget]): Android vitals counts all partial wake locks added together, "2 or
 *   more hours in a 24-hour period" as excessive (https://developer.android.com/google/play/vitals/excessive-wakelock).
 *   Each arm needs time left and is clamped to it (`min(timeoutMs, remaining)`), so the lock can't run past it; the time
 *   it was actually held is recorded at the next re-arm, release or end.
 *
 * The last arm before a limit is clamped to it and looked at again a few seconds before it runs out ([pauseFor]), so the
 * user is told while the lock still keeps the CPU awake.
 *
 * With the screen on or the phone plugged in, time isn't taken from the day: vitals' data "is collected when the device is
 * not charging and the screen is off" (https://support.google.com/googleplay/android-developer/answer/7385505). With the
 * screen on the lock is held whatever is left, so it's there when the screen goes off. A change of [terms] is taken over at
 * once and without letting go in between.
 *
 * Each arm that counts is also noted in [budget] as pending when it is taken ([WakeTimeAllowance.begin]), so an arm whose
 * process is killed before that still counts. A process that dies takes its wake locks with it, so the arm lasted until the
 * death at most, and never past its timeout; when the time of death is unknown, at most [refreshMs] and [SETTLE_SLACK_MS],
 * since a live process settles every arm within its refresh.
 *
 * When no time is left the run goes on in the foreground service without the lock, and [onStop] says why ([WakeStop]), also
 * while the screen is on, since that is when someone reads it; null once there is time, or nothing needs it.
 */
class RunWakeLock(
    private val handle: WakeLockHandle,
    private val timeoutMs: Long = TIMEOUT_MS,
    private val refreshMs: Long = REFRESH_MS,
    private val maxHold: (AwakeTime) -> Long = ::maxHoldMs,
    private val budget: WakeTimeAllowance = Unlimited,
    /** Less than this left in the budget counts as spent: arming for a few milliseconds would only spin. */
    private val minArmMs: Long = MIN_ARM_MS,
    /** Milliseconds from a clock that only goes forward, to measure how long the lock was held. */
    private val elapsedMs: () -> Long = { System.nanoTime() / NANOS_PER_MS },
    private val terms: StateFlow<WakeTerms> = MutableStateFlow(WakeTerms()),
    /**
     * The lock was armed with a full [timeoutMs] left of the day, so it really has time again, not just the seconds that
     * trickle back as entries age: of its usual limit (true), or only of the longer one the user allowed (false).
     */
    private val onBudgetRoom: (usual: Boolean) -> Unit = {},
    private val onStop: (WakeStop?) -> Unit = {},
) {
    private var stop: WakeStop? = null

    suspend fun holdWhile(needed: Flow<Boolean>, stillNeeded: () -> Boolean = { true }) {
        try {
            needed.distinctUntilChanged().collectLatest { on -> if (on) hold(stillNeeded) }
        } finally {
            say(null)
        }
    }

    private fun say(value: WakeStop?) {
        if (stop == value) return
        stop = value
        runCatching { onStop(value) }
    }

    /** One arm of the lock: when it was taken, for how long at most, under which terms, and its pending note in [budget]. */
    private class Arm(val at: Long, val timeout: Long, val terms: WakeTerms, val token: Long?)

    /** Takes the lock for [timeout]; one that counts is noted in [budget] first, so a process killed right after still counts it. */
    private fun arm(timeout: Long, now: WakeTerms): Arm {
        val token = if (now.counts) runCatching { budget.begin(timeout, minOf(timeout, refreshMs + SETTLE_SLACK_MS)) }.getOrNull() else null
        var taken = false
        try {
            handle.acquire(timeout)
            taken = true
        } finally {
            // acquire threw, so the lock wasn't taken: its note goes with no time.
            if (!taken && token != null) runCatching { budget.end(token, 0) }
        }
        return Arm(elapsedMs(), timeout, now, token)
    }

    /** Ends [arm], taking its time from the day if it counts; returns how long it was held with the screen off. */
    private fun settle(arm: Arm?): Long {
        if (arm == null) return 0
        val ms = (elapsedMs() - arm.at).coerceIn(0, arm.timeout)
        if (arm.terms.counts) runCatching { budget.end(arm.token, ms) }
        return if (arm.terms.screenOn) 0 else ms
    }

    /** What is left of the day under [time]. */
    private fun left(time: AwakeTime): Long = when (time) {
        AwakeTime.DAILY -> budget.remainingMs()
        AwakeTime.LONG -> budget.remainingMs(longer = true)
        AwakeTime.CHARGING -> Long.MAX_VALUE
    }

    /** What one look at the need, the terms and the time left comes to; [held]: how long this stretch was held so far. */
    private inner class Look(private val terms: WakeTerms, private val needed: Boolean, held: Long) {
        private val day: Long = left(terms.time)

        /** Time left with the screen off, in the day and in this stretch. */
        private val left: Long = minOf(day, maxHold(terms.time) - held)
        private val room = left >= minArmMs

        /** With the screen on the lock is held whatever is left, so it's there when the screen goes off. */
        val holds: Boolean = needed && (room || terms.screenOn)
        val timeout: Long = if (terms.screenOn) timeoutMs else minOf(timeoutMs, left)

        /** Keep going is no help either once the longer limit is used up as well. */
        val stop: WakeStop?
            get() = when {
                !needed || room -> null
                terms.stop == WakeStop.LIMIT && budget.remainingMs(longer = true) < minArmMs -> WakeStop.LONG_LIMIT
                else -> terms.stop
            }

        fun tellRoom() {
            val full = terms.time != AwakeTime.CHARGING && day >= timeoutMs
            if (needed && room && full) runCatching { onBudgetRoom(budget.remainingMs() >= timeoutMs) }
        }
    }

    /** How long after arming for [timeout] to look again: at the refresh, or a few seconds before a shorter arm runs out, never at once. */
    private fun pauseFor(timeout: Long): Long = minOf(refreshMs, maxOf(timeout - minArmMs / LEAD_PART, timeout / 2))

    /**
     * One stretch of need. Before each arm the need is checked afresh: while it's gone the lock is let go (and taken again
     * if it comes back), and once the stretch or the day has no time left it isn't armed with the screen off.
     */
    private suspend fun hold(stillNeeded: () -> Boolean) {
        var arm: Arm? = null
        try {
            var held = 0L
            var last = terms.value
            while (true) {
                held += settle(arm)
                arm = null
                val now = terms.value
                if (now.startsAfresh(last)) held = 0
                last = now
                val look = Look(now, stillNeeded(), held)
                if (look.holds) arm = arm(look.timeout, now)
                // Said before the lock is let go, or the CPU may sleep with it unsaid.
                say(look.stop)
                if (!look.holds) runCatching { handle.release() }
                look.tellRoom()
                withTimeoutOrNull(if (look.holds) pauseFor(look.timeout) else refreshMs) { terms.first { it != now } }
            }
        } finally {
            settle(arm)
            runCatching { handle.release() }
            say(null)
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
         * One stretch of holding by default: a minute under an hour. Android vitals also reports a partial wake lock as
         * stuck "when it lasts at least one hour in the background", and background there means "no part of your app is
         * visible to the user", with no exception for a foreground service
         * (https://developer.android.com/google/play/vitals/stuck-wakelock).
         */
        const val MAX_HOLD_MS = 59 * 60 * 1000L

        /** On the charger: twelve hours, a night and more. It costs no battery, so this is only for a run that never ends. */
        const val CHARGING_HOLD_MS = 12 * 60 * 60 * 1000L

        /** The longest stretch under [time]. */
        fun maxHoldMs(time: AwakeTime): Long = when (time) {
            AwakeTime.DAILY -> MAX_HOLD_MS
            AwakeTime.LONG -> WakeLockBudget.LONG_BUDGET_MS
            AwakeTime.CHARGING -> CHARGING_HOLD_MS
        }

        /**
         * The least budget worth arming for: thirty seconds. An entry that began before the 24-hour window frees
         * its time a millisecond at a time as it ages, and arming (and recording) for each of those would spin.
         */
        const val MIN_ARM_MS = 30_000L

        /** A clamped arm is looked at this part of [MIN_ARM_MS] before it runs out: five seconds, enough to post a notification. */
        private const val LEAD_PART = 6

        private const val NANOS_PER_MS = 1_000_000L

        /** No daily budget: the default, for callers and tests that don't track one. */
        private val Unlimited = object : WakeTimeAllowance {
            override fun remainingMs(longer: Boolean): Long = Long.MAX_VALUE
            override fun record(durationMs: Long) = Unit
            override fun begin(capMs: Long, fallbackCapMs: Long): Long? = null
            override fun end(token: Long?, durationMs: Long) = Unit
        }
    }
}

/**
 * Whether the running work needs the CPU now. A coding agent's turn does ([externalWorking]: [ExternalRuns.working], those
 * that don't only wait for the user). For Locus's own work, a chat counts as working when its own turn runs and doesn't wait on the user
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
internal fun runNeedsCpu(activeCount: Int, externalWorking: Int, states: Collection<RunState>, scheduledHelpers: Int = 0): Boolean {
    val own = states.filterNot { it.scheduled }
    val ownActive = activeCount - scheduledHelpers
    return when {
        externalWorking > 0 -> true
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
