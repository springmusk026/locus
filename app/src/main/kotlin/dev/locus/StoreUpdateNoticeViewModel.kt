package dev.locus

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.updates.StoreRestart
import dev.locus.core.data.updates.StoreUpdateCoordinator
import dev.locus.core.data.updates.StoreUpdateState
import dev.locus.core.data.updates.UpdateFlowLauncher
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** What the app-wide store-update notice says, if anything. */
sealed interface StoreUpdateNotice {
    /** Downloaded and waiting for a restart; [busy] while an agent task runs. */
    data class Ready(val busy: Boolean) : StoreUpdateNotice

    /** The task the restart waited for ended with Locus on screen: it restarts in a moment. */
    data object Restarting : StoreUpdateNotice
}

/**
 * Google Play's in-app updates outside Settings (docs/design/updates.md, "Play build"): the root screen
 * starts Play's screens through [attach], asks Play again on every return to Locus, and shows
 * "Update ready" once a flexible update is downloaded. Nothing happens in other builds ([enabled] false).
 */
@HiltViewModel
class StoreUpdateNoticeViewModel @Inject constructor(private val store: StoreUpdateCoordinator) : ViewModel() {
    val enabled: Boolean get() = store.enabled

    val notice: StateFlow<StoreUpdateNotice?> =
        combine(store.state, store.busy, store.restart, store.noticeDismissed) { state, busy, restart, dismissed ->
            noticeFor(state, busy, restart, dismissed)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun attach(launcher: UpdateFlowLauncher): () -> Unit = store.attach(launcher)
    fun onResume(canPrompt: Boolean) = store.onResume(canPrompt)
    fun onFlowResult(resultCode: Int) = store.onFlowResult(resultCode)
    fun restart() = store.requestRestart()
    fun notNow() = store.dismissNotice()
    fun cancelRestart() = store.cancelRestart()

    /** "Restart to update" on the restarting notice: no need to wait out the moment. */
    fun restartNow() {
        store.cancelRestart()
        store.requestRestart()
    }

    companion object {
        fun noticeFor(state: StoreUpdateState, busy: Boolean, restart: StoreRestart, dismissed: Boolean): StoreUpdateNotice? = when {
            state != StoreUpdateState.Downloaded -> null
            restart == StoreRestart.Restarting -> StoreUpdateNotice.Restarting
            // Waiting for the task: the user already chose; About says so.
            restart == StoreRestart.WaitingForTask || dismissed -> null
            else -> StoreUpdateNotice.Ready(busy)
        }
    }
}
