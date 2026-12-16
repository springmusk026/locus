package dev.locus.store.play

import android.app.Activity
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.testing.FakeAppUpdateManager
import com.google.android.play.core.install.model.ActivityResult
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallErrorCode
import dev.locus.core.data.updates.StoreUpdateProblem
import dev.locus.core.data.updates.StoreUpdateState
import dev.locus.core.data.updates.StoreUpdateType
import dev.locus.core.data.updates.UpdateFlowLauncher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Google Play's in-app updates as Locus reads them, driven by Play's own [FakeAppUpdateManager]
 * (https://developer.android.com/guide/playcore/in-app-updates/test): what's available, the flexible
 * flow from consent to restart, refusal, failures, and the urgent full-screen update.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PlayStoreUpdatesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val fake = FakeAppUpdateManager(context)
    private val updates = PlayStoreUpdates(fake)
    private val launcher = UpdateFlowLauncher { _, _, _, _ -> }

    @Test
    fun `nothing newer is up to date`() = runTest {
        fake.setUpdateNotAvailable()
        updates.refresh()
        assertEquals(StoreUpdateState.UpToDate, updates.state.value)
    }

    @Test
    fun `a Play task that was cancelled doesn't leave the check spinning`() = runTest {
        val cancelling = object : FakeAppUpdateManager(context) {
            override fun getAppUpdateInfo(): Task<AppUpdateInfo> = Tasks.forCanceled()
        }
        val updates = PlayStoreUpdates(cancelling)
        updates.refresh()
        assertEquals(StoreUpdateState.Idle, updates.state.value)
        assertFalse(updates.startFlow(StoreUpdateType.FLEXIBLE, launcher))
        assertEquals(StoreUpdateState.Idle, updates.state.value)
    }

    @Test
    fun `an available update carries its version, priority and age`() = runTest {
        fake.setUpdateAvailable(110)
        fake.setUpdatePriority(2)
        fake.setClientVersionStalenessDays(4)
        updates.refresh()
        val s = assertIs<StoreUpdateState.Available>(updates.state.value)
        assertEquals(110, s.versionCode)
        assertEquals(2, s.priority)
        assertEquals(4, s.stalenessDays)
        assertTrue(s.flexibleAllowed)
        assertFalse(s.urgent)
    }

    @Test
    fun `flexible - consent, download progress, downloaded, restart`() = runTest {
        fake.setUpdateAvailable(110)
        updates.refresh()
        assertTrue(updates.startFlow(StoreUpdateType.FLEXIBLE, launcher))
        assertTrue(fake.isConfirmationDialogVisible)

        fake.userAcceptsUpdate()
        updates.onFlowResult(Activity.RESULT_OK)
        assertEquals(StoreUpdateState.Pending, updates.state.value)

        fake.downloadStarts()
        fake.setTotalBytesToDownload(17_100_000)
        fake.setBytesDownloaded(12_300_000)
        val downloading = assertIs<StoreUpdateState.Downloading>(updates.state.value)
        assertEquals(12_300_000, downloading.bytes)
        assertEquals(17_100_000, downloading.total)

        fake.downloadCompletes()
        assertEquals(StoreUpdateState.Downloaded, updates.state.value)
        // Coming back to Locus later: Play still says it's downloaded.
        updates.refresh()
        assertEquals(StoreUpdateState.Downloaded, updates.state.value)

        updates.completeUpdate()
        assertTrue(fake.isInstallSplashScreenVisible)
        assertEquals(StoreUpdateState.Installing, updates.state.value)
    }

    @Test
    fun `refusing Play's prompt leaves the update on offer`() = runTest {
        fake.setUpdateAvailable(110)
        updates.refresh()
        updates.startFlow(StoreUpdateType.FLEXIBLE, launcher)
        fake.userRejectsUpdate()
        updates.onFlowResult(Activity.RESULT_CANCELED)
        assertIs<StoreUpdateState.Available>(updates.state.value)
    }

    @Test
    fun `a failed download or flow is a failure with Play's code`() = runTest {
        fake.setUpdateAvailable(110)
        updates.refresh()
        updates.startFlow(StoreUpdateType.FLEXIBLE, launcher)
        fake.userAcceptsUpdate()
        fake.downloadStarts()
        fake.setInstallErrorCode(InstallErrorCode.ERROR_INTERNAL_ERROR)
        fake.downloadFails()
        assertEquals(StoreUpdateState.Failed(StoreUpdateProblem.Failed(InstallErrorCode.ERROR_INTERNAL_ERROR)), updates.state.value)

        updates.dismissProblem()
        assertEquals(StoreUpdateState.Idle, updates.state.value)
        updates.onFlowResult(ActivityResult.RESULT_IN_APP_UPDATE_FAILED)
        assertIs<StoreUpdateState.Failed>(updates.state.value)
    }

    @Test
    fun `an urgent update can go full screen`() = runTest {
        fake.setUpdateAvailable(110, AppUpdateType.IMMEDIATE)
        fake.setUpdatePriority(5)
        updates.refresh()
        val s = assertIs<StoreUpdateState.Available>(updates.state.value)
        assertTrue(s.urgent)
        assertTrue(s.immediateAllowed)
        assertTrue(updates.startFlow(StoreUpdateType.IMMEDIATE, launcher))
        assertTrue(fake.isImmediateFlowVisible)
    }

    @Test
    fun `a type Play doesn't allow isn't started`() = runTest {
        fake.setUpdateAvailable(110, AppUpdateType.FLEXIBLE)
        updates.refresh()
        assertFalse(updates.startFlow(StoreUpdateType.IMMEDIATE, launcher))
        assertFalse(fake.isImmediateFlowVisible)
    }

    @Test
    fun `Play's error codes map to what the user can do`() {
        assertEquals(StoreUpdateProblem.NotOwned, PlayStoreUpdates.problemOf(InstallErrorCode.ERROR_APP_NOT_OWNED))
        assertEquals(StoreUpdateProblem.StoreMissing, PlayStoreUpdates.problemOf(InstallErrorCode.ERROR_PLAY_STORE_NOT_FOUND))
        assertEquals(StoreUpdateProblem.Unavailable, PlayStoreUpdates.problemOf(InstallErrorCode.ERROR_API_NOT_AVAILABLE))
        assertEquals(StoreUpdateProblem.Failed(InstallErrorCode.ERROR_INTERNAL_ERROR), PlayStoreUpdates.problemOf(InstallErrorCode.ERROR_INTERNAL_ERROR))
        assertEquals(
            StoreUpdateProblem.NotOwned,
            PlayStoreUpdates.problemOf(com.google.android.play.core.install.InstallException(InstallErrorCode.ERROR_APP_NOT_OWNED)),
        )
    }
}
