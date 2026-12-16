package dev.locus.store.play

import android.app.Activity
import android.content.IntentSender
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.common.IntentSenderForResultStarter
import com.google.android.play.core.install.InstallException
import com.google.android.play.core.install.InstallState
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.ActivityResult
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallErrorCode
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import dev.locus.core.data.updates.StoreUpdateProblem
import dev.locus.core.data.updates.StoreUpdateState
import dev.locus.core.data.updates.StoreUpdateType
import dev.locus.core.data.updates.StoreUpdates
import dev.locus.core.data.updates.UpdateFlowLauncher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [StoreUpdates] over Google Play's in-app updates (https://developer.android.com/guide/playcore/in-app-updates/kotlin-java).
 * The only code in Locus that uses the Play library. [StoreUpdateCoordinator][dev.locus.core.data.updates.StoreUpdateCoordinator]
 * decides when it's asked; this maps Play's answers and install events to [StoreUpdateState].
 */
class PlayStoreUpdates(private val manager: AppUpdateManager) : StoreUpdates {
    private val _state = MutableStateFlow<StoreUpdateState>(StoreUpdateState.Idle)
    override val state: StateFlow<StoreUpdateState> = _state.asStateFlow()

    /** Download and install progress of a flexible update; registered for the app's life (one per process). */
    private val listener = InstallStateUpdatedListener { s -> onInstallState(s) }

    init {
        manager.registerListener(listener)
    }

    override suspend fun refresh() {
        val before = _state.value
        if (before == StoreUpdateState.Idle || before is StoreUpdateState.Failed) _state.value = StoreUpdateState.Checking
        try {
            info()?.let { _state.value = stateOf(it) }
        } finally {
            // Play cancelled the task, or the caller went away: not left on "Checking".
            if (_state.value == StoreUpdateState.Checking) _state.value = before
        }
    }

    override suspend fun startFlow(type: StoreUpdateType, launcher: UpdateFlowLauncher): Boolean {
        // Each AppUpdateInfo starts one flow: always a fresh one.
        val info = info() ?: return false
        _state.value = stateOf(info)
        val playType = if (type == StoreUpdateType.IMMEDIATE) AppUpdateType.IMMEDIATE else AppUpdateType.FLEXIBLE
        val options = AppUpdateOptions.newBuilder(playType).build()
        val resumable = info.updateAvailability() == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS
        if (info.updateAvailability() != UpdateAvailability.UPDATE_AVAILABLE && !resumable) return false
        if (!resumable && !info.isUpdateTypeAllowed(options)) return false
        val starter = IntentSenderForResultStarter { sender, _, fillIn, flagsMask, flagsValues, _, _ ->
            launcher.launch(sender, fillIn, flagsMask, flagsValues)
        }
        return try {
            manager.startUpdateFlowForResult(info, starter, options, REQUEST_CODE)
        } catch (e: IntentSender.SendIntentException) {
            _state.value = StoreUpdateState.Failed(StoreUpdateProblem.Failed(InstallErrorCode.ERROR_INTERNAL_ERROR))
            false
        }
    }

    override fun onFlowResult(resultCode: Int) {
        when (resultCode) {
            // Accepted: the download starts; the listener reports it.
            Activity.RESULT_OK -> if (_state.value is StoreUpdateState.Available) _state.value = StoreUpdateState.Pending
            // Declined or closed: still available, offered in About.
            Activity.RESULT_CANCELED -> Unit
            ActivityResult.RESULT_IN_APP_UPDATE_FAILED -> _state.value = StoreUpdateState.Failed(StoreUpdateProblem.Failed(ActivityResult.RESULT_IN_APP_UPDATE_FAILED))
        }
    }

    override fun completeUpdate() {
        if (_state.value != StoreUpdateState.Downloaded) return
        _state.value = StoreUpdateState.Installing
        manager.completeUpdate().addOnFailureListener { e -> _state.value = StoreUpdateState.Failed(problemOf(e)) }
    }

    override fun dismissProblem() {
        if (_state.value is StoreUpdateState.Failed) _state.value = StoreUpdateState.Idle
    }

    private suspend fun info(): AppUpdateInfo? = try {
        manager.appUpdateInfo.await()
    } catch (e: CancellationException) {
        throw e
    } catch (_: PlayTaskCancelled) {
        // Nothing learned; the next check asks again.
        null
    } catch (e: Exception) {
        _state.value = StoreUpdateState.Failed(problemOf(e))
        null
    }

    private fun onInstallState(s: InstallState) {
        _state.value = when (s.installStatus()) {
            InstallStatus.PENDING -> StoreUpdateState.Pending
            InstallStatus.DOWNLOADING -> StoreUpdateState.Downloading(s.bytesDownloaded(), s.totalBytesToDownload())
            InstallStatus.DOWNLOADED -> StoreUpdateState.Downloaded
            InstallStatus.INSTALLING -> StoreUpdateState.Installing
            InstallStatus.INSTALLED -> StoreUpdateState.UpToDate
            InstallStatus.FAILED -> StoreUpdateState.Failed(problemOf(s.installErrorCode()))
            // Cancelled in Play: what was available still is.
            InstallStatus.CANCELED -> (lastAvailable ?: StoreUpdateState.UpToDate)
            else -> return
        }
    }

    /** The last "available" answer, to go back to after a cancelled download. */
    private var lastAvailable: StoreUpdateState.Available? = null

    private fun stateOf(info: AppUpdateInfo): StoreUpdateState = when (info.installStatus()) {
        InstallStatus.DOWNLOADED -> StoreUpdateState.Downloaded
        InstallStatus.DOWNLOADING -> StoreUpdateState.Downloading(info.bytesDownloaded(), info.totalBytesToDownload())
        InstallStatus.PENDING -> StoreUpdateState.Pending
        InstallStatus.INSTALLING -> StoreUpdateState.Installing
        else -> when (info.updateAvailability()) {
            UpdateAvailability.UPDATE_AVAILABLE -> StoreUpdateState.Available(
                versionCode = info.availableVersionCode(),
                priority = info.updatePriority(),
                stalenessDays = info.clientVersionStalenessDays(),
                flexibleAllowed = info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE),
                immediateAllowed = info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE),
            ).also { lastAvailable = it }
            // An immediate update Locus started that stopped part way (the app was closed).
            UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS -> StoreUpdateState.Stalled
            UpdateAvailability.UPDATE_NOT_AVAILABLE -> StoreUpdateState.UpToDate
            else -> StoreUpdateState.Failed(StoreUpdateProblem.Unavailable)
        }
    }

    internal companion object {
        /** Not read: results come back through the Activity Result launcher, not onActivityResult. */
        const val REQUEST_CODE = 0x5107

        fun problemOf(e: Exception): StoreUpdateProblem =
            if (e is InstallException) problemOf(e.errorCode) else StoreUpdateProblem.Failed(InstallErrorCode.ERROR_UNKNOWN)

        fun problemOf(code: Int): StoreUpdateProblem = when (code) {
            InstallErrorCode.ERROR_APP_NOT_OWNED -> StoreUpdateProblem.NotOwned
            InstallErrorCode.ERROR_PLAY_STORE_NOT_FOUND -> StoreUpdateProblem.StoreMissing
            InstallErrorCode.ERROR_API_NOT_AVAILABLE, InstallErrorCode.ERROR_INSTALL_UNAVAILABLE, InstallErrorCode.ERROR_INSTALL_NOT_ALLOWED -> StoreUpdateProblem.Unavailable
            else -> StoreUpdateProblem.Failed(code)
        }
    }
}
