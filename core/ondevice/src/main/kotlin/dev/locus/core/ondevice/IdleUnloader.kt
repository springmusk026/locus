package dev.locus.core.ondevice

import dev.locus.core.model.DeviceState
import dev.locus.core.model.PowerPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.launch

/**
 * Unloads an on-device model that has sat idle for [PowerPolicy.idleUnloadMs]: 10 minutes normally,
 * 2 in battery saver or while hot, 20 seconds once Android says memory is short. The idle time counts from
 * when the model last finished work, so a change of conditions shortens the wait without restarting it, and a
 * model that is generating is never unloaded.
 *
 * While an agent run that used the model is still going ([inUse]: a long tool call, a live wait for an approval or
 * a question to the user count too), it isn't idle and no wait runs; the idle time then counts from when the last
 * such run ended (#811). A run parked on an approval has ended. When memory is short the wait is still 20 seconds
 * from when it stopped generating, even mid-run.
 *
 * Once no Locus screen is visible the wait is a minute from when the screens were hidden, the model went idle or
 * the last run using it ended, whichever is last ([PowerPolicy.idleUnloadAt]); other changes while hidden (the battery
 * percent) don't restart that minute. Before this, a 2.6–3.7 GB model stayed loaded until the process died.
 *
 * [now] is a monotonic clock in milliseconds (virtual time in tests); [unload] may refuse (returns
 * false) when the model's lock is busy. It's then tried again every [retryMs] while the model stays
 * idle, so a refusal never leaves it loaded for good; any work in between starts the wait again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class IdleUnloader(
    scope: CoroutineScope,
    idle: Flow<Boolean>,
    conditions: Flow<DeviceState>,
    inUse: Flow<Boolean> = flowOf(false),
    now: () -> Long = { System.nanoTime() / 1_000_000 },
    retryMs: Long = RETRY_MS,
    unload: suspend () -> Boolean,
) {
    init {
        scope.launch {
            val idleSince = idle.distinctUntilChanged().map { if (it) now() else null }
            // Whether a run holds the model, and since when none has (set as the last one lets go).
            val runs = inUse.distinctUntilChanged().map { Runs(it, if (it) null else now()) }
            // When the screens were last hidden: set as uiHidden turns on, kept through other changes, cleared on return.
            val screens = conditions.scan<DeviceState, Screens?>(null) { last, state ->
                Screens(state, if (state.uiHidden) last?.hiddenSince ?: now() else null)
            }.filterNotNull()
            combine(idleSince, runs, screens) { since, r, s -> since?.let { PowerPolicy.idleUnloadAt(s.state, it, s.hiddenSince, r.inUse, r.until) } }
                .distinctUntilChanged()
                .collectLatest { deadline ->
                    if (deadline == null) return@collectLatest
                    delay((deadline - now()).coerceAtLeast(0))
                    while (!unload()) delay(retryMs)
                }
        }
    }
}

/** Whether an agent run holds the model ([inUse]), and since when none has ([until], null while one does). */
private class Runs(val inUse: Boolean, val until: Long?)

/** The conditions now, and since when no screen has been visible (null while one is). */
private class Screens(val state: DeviceState, val hiddenSince: Long?)

/** How long [IdleUnloader] waits before asking again when an unload was refused. */
private const val RETRY_MS = 30_000L

/** What an on-device reply stopped for critical heat ends with, so the user (and the model next turn) see why. */
object HeatStop {
    fun note(droppedCalls: Int = 0): String = buildString {
        append("\n\n[Stopped early: the phone reached a critical temperature, so Locus stopped the on-device model to let it cool down. ")
        append("What it wrote so far is kept.")
        if (droppedCalls > 0) append(if (droppedCalls == 1) " A tool call it had started was not run." else " $droppedCalls tool calls it had started were not run.")
        append(" Send a message to continue once the phone has cooled.]")
    }
}
