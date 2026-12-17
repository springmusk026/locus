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
 */
class RunWakeLock(
    private val handle: WakeLockHandle,
    private val timeoutMs: Long = TIMEOUT_MS,
    private val refreshMs: Long = REFRESH_MS,
    private val maxHoldMs: Long = MAX_HOLD_MS,
) {
    suspend fun holdWhile(needed: Flow<Boolean>, stillNeeded: () -> Boolean = { true }) {
        needed.distinctUntilChanged().collectLatest { on -> if (on) hold(stillNeeded) }
    }

    /**
     * One stretch of need. Before each arm the need is checked afresh: while it's gone the lock is let go
     * (and taken again if it comes back), and once [maxHoldMs] of holding is used up it isn't armed again
     * until the flow says no and then yes.
     */
    private suspend fun hold(stillNeeded: () -> Boolean) {
        try {
            var held = 0L
            while (true) {
                if (held + timeoutMs <= maxHoldMs && stillNeeded()) {
                    handle.acquire(timeoutMs)
                    held += refreshMs
                } else {
                    runCatching { handle.release() }
                }
                delay(refreshMs)
            }
        } finally {
            runCatching { handle.release() }
        }
    }

    companion object {
        /** Ten minutes: the most one forgotten refresh can cost. */
        const val TIMEOUT_MS = 10 * 60 * 1000L

        /** Re-armed well before it would run out. */
        const val REFRESH_MS = 4 * 60 * 1000L

        /**
         * One stretch of holding: an hour. Android vitals counts partial wake locks held two hours or more
         * in a day as excessive, foreground service or not (docs/design/stay-awake.md).
         */
        const val MAX_HOLD_MS = 60 * 60 * 1000L
    }
}

/**
 * Whether the running work needs the CPU now. A coding agent's turn always does (Locus can't see inside
 * it). For Locus's own work, a chat counts as working when its own turn runs and doesn't wait on the user
 * (an approval, a question or a budget pause), or when more of its helpers run than wait on the user
 * (a helper's approval or question carries its origin). When everything waits on the user nothing
 * happens until they answer, and the phone may sleep. Work that shows in no chat (a summary starting)
 * counts as working.
 */
internal fun runNeedsCpu(activeCount: Int, externalActive: Int, states: Collection<RunState>): Boolean = when {
    externalActive > 0 -> true
    activeCount == 0 -> false
    states.none { it.running || it.helpers > 0 } -> true
    else -> states.any(::working)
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
