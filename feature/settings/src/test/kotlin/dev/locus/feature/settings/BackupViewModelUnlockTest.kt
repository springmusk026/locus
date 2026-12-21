package dev.locus.feature.settings

import android.net.Uri
import androidx.compose.runtime.snapshots.Snapshot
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
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Restore up to the preview: the file is checked, the password is wiped after every try, right or wrong, and
 * nothing is restored by unlocking alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupViewModelUnlockTest {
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

    private suspend fun TestScope.atPassword(vm: BackupViewModel) {
        vm.pickedRestoreFile(file)
        runCurrent()
        assertEquals(RestoreStep.Password(file), vm.state.value.restore)
    }

    @Test
    fun `a cancelled picker changes nothing, and there is nothing to unlock`() = test { vm ->
        vm.pickedRestoreFile(null)
        runCurrent()
        assertEquals(RestoreStep.Idle, vm.state.value.restore)
        vm.unlock("fake pass")
        runCurrent()
        assertTrue(actions.verifyPasswords.isEmpty())
        assertEquals(RestoreStep.Idle, vm.state.value.restore)
    }

    @Test
    fun `a file that isn't a backup is marked unreadable before any password`() = test { vm ->
        actions.inspectFailure = BackupException(BackupError.NotABackup)
        vm.pickedRestoreFile(file)
        runCurrent()
        val step = assertIs<RestoreStep.Password>(vm.state.value.restore)
        assertTrue(step.unreadable)
        assertEquals(UiText.Res(R.string.settings_backup_error_not_a_backup), step.error)
    }

    @Test
    fun `the right password reaches the preview, is wiped, and restores nothing yet`() = test { vm ->
        atPassword(vm)
        vm.unlock("fake restore pass")
        runCurrent()

        assertEquals(listOf("fake restore pass"), actions.verifySaw)
        assertTrue(wiped(actions.verifyPasswords.single()))
        assertEquals(RestoreStep.Preview(FakeBackupActions.MANIFEST), vm.state.value.restore)
        assertEquals(0, actions.restores)
    }

    @Test
    fun `a wrong password asks again and is wiped`() = test { vm ->
        atPassword(vm)
        actions.verifyFailure = BackupException(BackupError.WrongPassword)
        vm.unlock("fake wrong pass")
        runCurrent()

        assertTrue(wiped(actions.verifyPasswords.single()))
        val step = assertIs<RestoreStep.Password>(vm.state.value.restore)
        assertEquals(file, step.uri)
        assertEquals(UiText.Res(R.string.settings_backup_error_wrong_password), step.error)
        assertEquals(0, actions.restores)
    }

    @Test
    fun `a damaged file says so and wipes the password`() = test { vm ->
        atPassword(vm)
        actions.verifyFailure = BackupException(BackupError.Damaged)
        vm.unlock("fake pass")
        runCurrent()

        assertTrue(wiped(actions.verifyPasswords.single()))
        assertEquals(UiText.Res(R.string.settings_backup_error_damaged), (vm.state.value.restore as RestoreStep.Password).error)
    }

    @Test
    fun `no room to unpack says how much is needed`() = test { vm ->
        atPassword(vm)
        actions.verifyFailure = BackupException(BackupError.NoSpace, neededBytes = 5_000, freeBytes = 2_000)
        vm.unlock("fake pass")
        runCurrent()

        val step = assertIs<RestoreStep.Password>(vm.state.value.restore)
        assertEquals(SpaceNeeded(5_000, 2_000), step.noSpace)
        assertEquals(3_000, step.noSpace?.shortBytes)
        assertTrue(wiped(actions.verifyPasswords.single()))
    }

    @Test
    fun `closing while checking stops it, wipes the password and drops what was unpacked`() = test { vm ->
        atPassword(vm)
        actions.verifyGate = CompletableDeferred()
        vm.unlock("fake pass")
        runCurrent()
        val checking = assertIs<RestoreStep.Verifying>(vm.state.value.restore)
        assertEquals(FakeBackupActions.WHOLE, checking.progress.total)

        vm.closeRestore()
        runCurrent()
        assertTrue(wiped(actions.verifyPasswords.single()))
        assertEquals(1, actions.discards)
        // The check finishing late doesn't bring the preview back.
        actions.verifyGate?.complete(Unit)
        runCurrent()
        assertEquals(RestoreStep.Idle, vm.state.value.restore)
        assertEquals(0, actions.restores)
    }

    @Test
    fun `unlocking empties the password field at once`() = test { vm ->
        atPassword(vm)
        // In a snapshot of its own, so no write is left pending in the global one (see BackupPasswordRotationTest).
        Snapshot.withMutableSnapshot {
            vm.passwords.restore = "fake typed pass"
            vm.unlock(vm.passwords.restore)
            assertTrue(vm.passwords.isEmpty)
        }
        runCurrent()
        assertEquals(listOf("fake typed pass"), actions.verifySaw)
    }
}
