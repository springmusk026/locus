package dev.locus.core.data.updates

import android.content.Intent
import android.content.IntentSender
import kotlinx.coroutines.flow.StateFlow

/**
 * Updates that the store which installed Locus runs itself: Google Play's in-app updates in the Play
 * build (docs/design/updates.md, "Play build"). Only the `:store:play` module implements it, and only
 * the Play build includes that module, so the GitHub and F-Droid builds get an empty
 * `Optional<StoreUpdates>` and carry no store library. No store type appears here.
 *
 * [StoreUpdateCoordinator] decides when to call these: never in a debug build or an install that
 * didn't come from the store, and never a restart while an agent task runs.
 */
interface StoreUpdates {
    val state: StateFlow<StoreUpdateState>

    /** Asks the store what's available and how a running update stands. */
    suspend fun refresh()

    /**
     * Starts the store's own update screen for [type] through [launcher]. Returns false when this type
     * isn't allowed now or nothing is available; the state then says why.
     */
    suspend fun startFlow(type: StoreUpdateType, launcher: UpdateFlowLauncher): Boolean

    /** The store's update screen closed with [resultCode] (`Activity.RESULT_OK`, `RESULT_CANCELED`, or a failure). */
    fun onFlowResult(resultCode: Int)

    /** Installs a downloaded flexible update. Locus restarts (in front) or is replaced silently (in the background). */
    fun completeUpdate()

    /** Back from a failure to what the store last said. */
    fun dismissProblem()
}

enum class StoreUpdateType {
    /** The store asks, downloads in the background while Locus is used, and Locus restarts when the user says so. */
    FLEXIBLE,

    /** The store's full-screen update, which replaces Locus at once. Only for urgent updates. */
    IMMEDIATE,
}

/**
 * Starts the store's screen for a result. The app's root composable implements it with
 * `ActivityResultContracts.StartIntentSenderForResult`; the result comes back through
 * [StoreUpdates.onFlowResult].
 */
fun interface UpdateFlowLauncher {
    fun launch(sender: IntentSender, fillInIntent: Intent?, flagsMask: Int, flagsValues: Int)
}

/** Where a store update stands. */
sealed interface StoreUpdateState {
    /** Not asked yet. */
    data object Idle : StoreUpdateState
    data object Checking : StoreUpdateState
    data object UpToDate : StoreUpdateState

    /**
     * A newer version is in the store. [priority] is the release's in-app update priority (0 to 5, 0 when
     * unset); [stalenessDays] is how long this phone has been offered it (null when the store doesn't say).
     */
    data class Available(
        val versionCode: Int,
        val priority: Int = 0,
        val stalenessDays: Int? = null,
        val flexibleAllowed: Boolean = true,
        val immediateAllowed: Boolean = false,
    ) : StoreUpdateState {
        /** Urgent enough for the full-screen update (docs/design/updates.md: priority 4 or 5). */
        val urgent: Boolean get() = priority >= URGENT_PRIORITY
    }

    /** The user agreed; the store hasn't started downloading yet. */
    data object Pending : StoreUpdateState

    data class Downloading(val bytes: Long, val total: Long) : StoreUpdateState {
        val fraction: Float? get() = if (total > 0) (bytes.toFloat() / total).coerceIn(0f, 1f) else null
    }

    /** Downloaded: a restart installs it. */
    data object Downloaded : StoreUpdateState
    data object Installing : StoreUpdateState

    /** A full-screen update that stopped part way (Locus was closed): it has to be started again. */
    data object Stalled : StoreUpdateState

    data class Failed(val problem: StoreUpdateProblem) : StoreUpdateState

    companion object {
        const val URGENT_PRIORITY = 4
    }
}

/** Why a store update can't go on, each with its own words in About. */
sealed interface StoreUpdateProblem {
    /** This copy didn't come from the store under this account. */
    data object NotOwned : StoreUpdateProblem

    /** The store app is missing, disabled or not the official one. */
    data object StoreMissing : StoreUpdateProblem

    /** The store can't do in-app updates on this phone or account right now. */
    data object Unavailable : StoreUpdateProblem

    /** The download or install failed; [code] is the store's error code, for a report. */
    data class Failed(val code: Int) : StoreUpdateProblem
}
