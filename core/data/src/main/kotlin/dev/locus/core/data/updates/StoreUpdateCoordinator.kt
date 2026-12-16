package dev.locus.core.data.updates

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Where a restart to install a downloaded update stands. */
enum class StoreRestart {
    /** Nothing asked. */
    None,

    /** The user asked while an agent task runs: it happens when the last one ends. */
    WaitingForTask,

    /** The task ended with Locus on screen: it restarts in a moment unless the user says Not now. */
    Restarting,
}

/**
 * When Locus lets the store update it (docs/design/updates.md, "Play build"):
 * - Only with a store implementation present ([StoreUpdates], the Play build), a release build, and an
 *   install that came from that store ([gate]); otherwise nothing here calls the store at all.
 * - Never a restart while an agent task runs ([busy]): Restart becomes "Restart when your task
 *   finishes", and the restart happens when the last task ends: on screen after a short notice with
 *   Not now, in the background silently.
 * - The store's own consent screen at most once per version, for an update that's been out a few
 *   days or has a priority, never during setup or a task. The full-screen update only for an urgent
 *   one (priority 4 or 5) with nothing running.
 */
class StoreUpdateCoordinator(
    /** The store's updates when [gate] allows them, else null. */
    private val updates: StoreUpdates?,
    /** Whether an agent task runs now. */
    private val busyNow: () -> Boolean,
    /** Emits whenever that may have changed. */
    busyChanges: Flow<Any?>,
    private val foreground: () -> Boolean,
    private val cache: UpdateCacheStore,
    private val scope: CoroutineScope,
    private val restartDelayMillis: Long = RESTART_NOTICE_MILLIS,
    /** Whether Locus shows its lock screen: the restart notice can't be seen or stopped then. */
    private val locked: Flow<Boolean> = flowOf(false),
) {
    /** Whether this install updates through the store; About shows the store's section when it does. */
    val enabled: Boolean get() = updates != null

    val state: StateFlow<StoreUpdateState> = updates?.state ?: MutableStateFlow(StoreUpdateState.Idle)

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _restart = MutableStateFlow(StoreRestart.None)
    val restart: StateFlow<StoreRestart> = _restart.asStateFlow()

    private val _noticeDismissed = MutableStateFlow(false)

    /** "Not now" on the app-wide "Update ready" notice: it stays away until Locus starts again. */
    val noticeDismissed: StateFlow<Boolean> = _noticeDismissed.asStateFlow()

    fun dismissNotice() {
        _noticeDismissed.value = true
    }

    private var launcher: UpdateFlowLauncher? = null
    private var restartJob: Job? = null
    private val _locked = MutableStateFlow(false)

    /** The full-screen flow Locus started by itself and hasn't heard back from: its version code. */
    private var immediateAsked: Int? = null

    /** Versions whose full-screen flow the user closed or that failed: not forced again in this process. */
    private val immediateDeclined = mutableSetOf<Int>()

    init {
        if (updates != null) {
            scope.launch { busyChanges.collect { _busy.value = busyNow() } }
            scope.launch { locked.collect { _locked.value = it } }
            scope.launch {
                // A run's state can change a moment before it stops counting: look again while a restart waits.
                _restart.collectLatest { r ->
                    while (r == StoreRestart.WaitingForTask) {
                        delay(RECHECK_MILLIS)
                        _busy.value = busyNow()
                    }
                }
            }
            scope.launch {
                // A restart waiting for a task goes ahead once nothing runs and the update is still there.
                combine(this@StoreUpdateCoordinator.busy, _restart, state) { b, r, s -> Triple(b, r, s) }.collect { (b, r, s) ->
                    when {
                        r == StoreRestart.None -> Unit
                        s != StoreUpdateState.Downloaded -> cancelRestart()
                        b && r == StoreRestart.Restarting -> {
                            restartJob?.cancel()
                            _restart.value = StoreRestart.WaitingForTask
                        }
                        !b && r == StoreRestart.WaitingForTask -> restartWhenIdle()
                    }
                }
            }
        }
    }

    /** The root screen's way to start the store's screens; detach when it leaves composition. */
    fun attach(launcher: UpdateFlowLauncher): () -> Unit {
        this.launcher = launcher
        return { if (this.launcher === launcher) this.launcher = null }
    }

    /**
     * Locus came to the front: asks the store again, resumes a full-screen update that stopped part
     * way, and offers the store's consent screen when the update is due. [canPrompt] is false during
     * setup, when nothing opens by itself. A full-screen update the user closed, or that failed, isn't
     * forced again for that version: the consent screen and About offer it instead.
     */
    fun onResume(canPrompt: Boolean) {
        val updates = updates ?: return
        scope.launch {
            updates.refresh()
            val launcher = launcher ?: return@launch
            if (!canPrompt || busyFresh) return@launch
            suspend fun startImmediate(key: Int) {
                immediateAsked = key
                if (!updates.startFlow(StoreUpdateType.IMMEDIATE, launcher)) immediateAsked = null
            }
            val s = updates.state.value
            val immediate = immediateKey(s, immediateDeclined)
            when {
                immediate != null -> startImmediate(immediate)
                s is StoreUpdateState.Available && s.flexibleAllowed && due(s) && cache.firstAsk(s.versionCode) ->
                    updates.startFlow(StoreUpdateType.FLEXIBLE, launcher)
            }
        }
    }

    /** Check now, from About. */
    fun check() {
        val updates = updates ?: return
        scope.launch { updates.refresh() }
    }

    /**
     * Update (or Resume), from About or the notice: the store's consent screen and a download in the
     * background, or its full-screen flow when that's all the store allows or one stopped part way.
     * The full-screen flow restarts Locus, so not while a task runs.
     */
    fun update() {
        val updates = updates
        val launcher = launcher
        if (updates == null || launcher == null) return
        val s = updates.state.value
        val immediate = s == StoreUpdateState.Stalled || (s is StoreUpdateState.Available && !s.flexibleAllowed && s.immediateAllowed)
        if (immediate && busyFresh) return
        scope.launch { updates.startFlow(if (immediate) StoreUpdateType.IMMEDIATE else StoreUpdateType.FLEXIBLE, launcher) }
    }

    fun onFlowResult(resultCode: Int) {
        val updates = updates ?: return
        immediateAsked?.let { if (resultCode != RESULT_OK) immediateDeclined += it }
        immediateAsked = null
        updates.onFlowResult(resultCode)
    }

    /** Restart to update: now when nothing runs, else when the last task ends. */
    fun requestRestart() {
        val updates = updates ?: return
        if (updates.state.value != StoreUpdateState.Downloaded) return
        if (busyFresh) {
            _restart.value = StoreRestart.WaitingForTask
        } else {
            _restart.value = StoreRestart.None
            updates.completeUpdate()
        }
    }

    /** Not now: the update stays downloaded; Restart is offered again. */
    fun cancelRestart() {
        restartJob?.cancel()
        restartJob = null
        _restart.value = StoreRestart.None
    }

    fun dismissProblem() = updates?.dismissProblem()

    /** Whether a task runs, asked now: a run counts a moment before [busyChanges] says so. */
    private val busyFresh: Boolean get() = busyNow().also { _busy.value = it }

    private fun restartWhenIdle() {
        val updates = updates ?: return
        when {
            busyFresh -> _restart.value = StoreRestart.WaitingForTask
            // In the background the store installs it silently; nobody is interrupted.
            !foreground() -> {
                _restart.value = StoreRestart.None
                updates.completeUpdate()
            }
            else -> countDownToRestart(updates)
        }
    }

    /** On screen: "Restarting to update" for [restartDelayMillis], then the restart unless stopped. */
    private fun countDownToRestart(updates: StoreUpdates) {
        _restart.value = StoreRestart.Restarting
        restartJob?.cancel()
        restartJob = scope.launch {
            // The notice runs only while it can be seen: locking Locus starts it over after unlocking.
            do {
                _locked.first { !it }
                val lockedDuring = withTimeoutOrNull(restartDelayMillis) { _locked.first { it } } != null
            } while (lockedDuring)
            if (_restart.value != StoreRestart.Restarting) return@launch
            if (busyFresh) {
                _restart.value = StoreRestart.WaitingForTask
            } else {
                _restart.value = StoreRestart.None
                updates.completeUpdate()
            }
        }
    }


    companion object {
        /** How long "Restarting to update" shows before Locus restarts, so Not now can be reached. */
        const val RESTART_NOTICE_MILLIS = 8_000L
        private const val RECHECK_MILLIS = 3_000L

        /** [immediateDeclined]'s key for a stalled full-screen update, whose version the store doesn't say. */
        private const val STALLED = -1

        /** `Activity.RESULT_OK`: the store's screen was accepted. */
        private const val RESULT_OK = -1

        /** Days an update has been out before Locus asks without being asked (docs/design/updates.md). */
        const val PROMPT_AFTER_DAYS = 3

        /** A release priority from which Locus asks at once. */
        const val PROMPT_PRIORITY = 2

        /** The installer package of Google Play. */
        const val PLAY_INSTALLER = "com.android.vending"

        /**
         * Whether the store may be asked at all: an implementation is present (the Play build), this is
         * a release build (the debug app is never on the store), and the store installed this copy
         * ([installerName] as [StoreInstallers] names it). Anything else would only get "not owned" errors.
         */
        fun gate(present: Boolean, debug: Boolean, installerName: String?): Boolean =
            present && !debug && installerName != null && installerName == StoreInstallers.nameOf(PLAY_INSTALLER)

        /** Whether an available update is due for the store's consent screen without the user asking. */
        /**
         * The full-screen flow Locus starts by itself for [s], as [immediateDeclined]'s key: a stalled one
         * to resume, or an urgent one the store allows; none for a version the user already closed.
         */
        internal fun immediateKey(s: StoreUpdateState, declined: Set<Int>): Int? = when {
            s == StoreUpdateState.Stalled -> STALLED
            s is StoreUpdateState.Available && s.urgent && s.immediateAllowed -> s.versionCode
            else -> null
        }?.takeIf { it !in declined }

        fun due(s: StoreUpdateState.Available): Boolean =
            s.priority >= PROMPT_PRIORITY || (s.stalenessDays ?: 0) >= PROMPT_AFTER_DAYS
    }
}

/** Whether the store's consent screen hasn't opened by itself for [versionCode] yet; records that it now has. */
private suspend fun UpdateCacheStore.firstAsk(versionCode: Int): Boolean {
    var first = false
    update { c -> if (c.storePromptedVersion == versionCode) c else c.copy(storePromptedVersion = versionCode).also { first = true } }
    return first
}
