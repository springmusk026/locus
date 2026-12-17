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
 * is armed for [timeoutMs] and re-armed every [refreshMs] while still needed, so a bug that never says
 * "done" costs at most one timeout after the refreshing stops. It is released the moment the flow says
 * no, when the collecting coroutine is cancelled (the service ends) and when the flow fails.
 */
class RunWakeLock(
    private val handle: WakeLockHandle,
    private val timeoutMs: Long = TIMEOUT_MS,
    private val refreshMs: Long = REFRESH_MS,
) {
    suspend fun holdWhile(needed: Flow<Boolean>) {
        needed.distinctUntilChanged().collectLatest { on -> if (on) hold() }
    }

    private suspend fun hold() {
        try {
            while (true) {
                handle.acquire(timeoutMs)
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
    }
}

/**
 * Whether the running work needs the CPU now. A coding agent's turn always does (Locus can't see inside
 * it). Locus's own runs do unless every one is waiting on the user (an approval, a question or a budget
 * pause) with no helper working for it: then nothing happens until the user answers, and the phone may
 * sleep. Work that shows no running chat (a summary, a scheduled run starting) counts as working.
 */
internal fun runNeedsCpu(activeCount: Int, externalActive: Int, states: Collection<RunState>): Boolean {
    val running = states.filter { it.running }
    return when {
        externalActive > 0 -> true
        activeCount == 0 -> false
        running.isEmpty() -> true
        else -> running.any { it.helpers > 0 || (it.approvals.isEmpty() && it.questions.isEmpty() && it.budgetPause == null) }
    }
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
