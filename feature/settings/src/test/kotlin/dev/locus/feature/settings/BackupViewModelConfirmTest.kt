package dev.locus.feature.settings

import android.net.Uri
import dev.locus.core.data.backup.BackupError
import dev.locus.core.data.backup.BackupException
import dev.locus.core.designsystem.UiText
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Restore from the preview on: only the user's Restore runs it, a refusal comes back to the preview, and a
 * verified backup that isn't restored is dropped when the sheet closes or the screen goes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupViewModelConfirmTest {
    @get:Rule
    val main = MainDispatcherRule(StandardTestDispatcher())

    private val host = ViewModelHost()
    private val actions = FakeBackupActions()
    private val file = Uri.parse("content://example.downloads/backup.locusbackup")

    private fun test(block: suspend TestScope.(BackupViewModel) -> Unit) = runTest(main.dispatcher) {
        val vm = host.add(BackupViewModel(actions))
        try {
            runCurrent()
            block(vm)
        } finally {
            host.clear()
        }
    }

    private suspend fun TestScope.atPreview(vm: BackupViewModel) {
        vm.pickedRestoreFile(file)
        runCurrent()
        vm.unlock("fake pass")
        runCurrent()
        assertIs<RestoreStep.Preview>(vm.state.value.restore)
    }

    @Test
    fun `restore never runs before the preview`() = test { vm ->
        vm.confirmRestore()
        runCurrent()
        vm.pickedRestoreFile(file)
        runCurrent()
        vm.confirmRestore()
        runCurrent()
        actions.verifyGate = CompletableDeferred()
        vm.unlock("fake pass")
        runCurrent()
        assertIs<RestoreStep.Verifying>(vm.state.value.restore)
        vm.confirmRestore()
        runCurrent()

        assertEquals(0, actions.restores)
        assertIs<RestoreStep.Verifying>(vm.state.value.restore)
    }

    @Test
    fun `confirming from the preview restores`() = test { vm ->
        atPreview(vm)
        actions.restoreGate = CompletableDeferred()
        vm.confirmRestore()
        runCurrent()
        assertEquals(1, actions.restores)
        assertEquals(RestoreStep.Restoring, vm.state.value.restore)
    }

    @Test
    fun `the backup's permissions stay out unless the preview's switch is on, and the choice survives a failed try`() = test { vm ->
        vm.setWithPermissions(true)
        atPreview(vm)
        assertFalse(assertIs<RestoreStep.Preview>(vm.state.value.restore).withPermissions, "off whenever a preview opens")
        actions.restoreFailure = IOException("fake disk error")
        vm.confirmRestore()
        runCurrent()
        vm.setWithPermissions(true)
        vm.confirmRestore()
        runCurrent()
        assertTrue(assertIs<RestoreStep.Preview>(vm.state.value.restore).withPermissions)
        vm.confirmRestore()
        runCurrent()
        vm.setWithPermissions(false)
        vm.confirmRestore()
        runCurrent()
        assertEquals(listOf(false, true, true, false), actions.restoredWithPermissions)
    }

    @Test
    fun `a run in progress refuses the restore and keeps the preview`() = test { vm ->
        atPreview(vm)
        actions.restoreFailure = BackupException(BackupError.RunActive)
        vm.confirmRestore()
        runCurrent()

        val step = assertIs<RestoreStep.Preview>(vm.state.value.restore)
        assertEquals(FakeBackupActions.MANIFEST, step.manifest)
        assertEquals(UiText.Res(R.string.settings_backup_error_run_active), step.error)
        assertEquals(0, actions.discards)
    }

    @Test
    fun `a disk error while restoring gives the system's reason`() = test { vm ->
        atPreview(vm)
        actions.restoreFailure = IOException("fake disk error")
        vm.confirmRestore()
        runCurrent()

        val step = assertIs<RestoreStep.Preview>(vm.state.value.restore)
        assertEquals(UiText.Res(R.string.settings_backup_error_read, UiText.Plain("fake disk error")), step.error)
    }

    @Test
    fun `closing the preview drops the verified backup`() = test { vm ->
        atPreview(vm)
        vm.closeRestore()
        runCurrent()
        assertEquals(RestoreStep.Idle, vm.state.value.restore)
        assertEquals(1, actions.discards)
        assertEquals(0, actions.restores)
    }

    @Test
    fun `leaving the screen at the preview drops the verified backup`() = runTest(main.dispatcher) {
        val vm = host.add(BackupViewModel(actions))
        atPreview(vm)
        host.clear()
        assertEquals(1, actions.discards)
        assertEquals(0, actions.restores)
    }

    @Test
    fun `leaving the screen while restoring keeps what is being restored`() = runTest(main.dispatcher) {
        val vm = host.add(BackupViewModel(actions))
        atPreview(vm)
        actions.restoreGate = CompletableDeferred()
        vm.confirmRestore()
        runCurrent()
        assertEquals(RestoreStep.Restoring, vm.state.value.restore)
        host.clear()
        assertEquals(0, actions.discards)
    }

    @Test
    fun `leaving the screen wipes a password still waiting for the save dialog`() = runTest(main.dispatcher) {
        val vm = host.add(BackupViewModel(actions))
        vm.setBackupPassword("fake pass")
        val pending = assertNotNull(vm.pendingPassword())
        assertFalse(wiped(pending))
        host.clear()
        assertTrue(wiped(pending))
    }
}
