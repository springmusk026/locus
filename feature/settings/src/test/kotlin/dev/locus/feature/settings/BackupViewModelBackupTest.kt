package dev.locus.feature.settings

import android.net.Uri
import dev.locus.core.data.backup.BackupOptions
import dev.locus.core.designsystem.UiText
import dev.locus.core.model.SettingsDestination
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Making a backup: the password reaches the manager once and is wiped after, whatever the outcome. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupViewModelBackupTest {
    @get:Rule
    val main = MainDispatcherRule(StandardTestDispatcher())

    private val host = ViewModelHost()
    private val actions = FakeBackupActions()
    private val target = Uri.parse("content://example.documents/backup.locusbackup")

    private fun test(block: suspend TestScope.(BackupViewModel) -> Unit) = runTest(main.dispatcher) {
        val vm = host.add(BackupViewModel(actions))
        try {
            runCurrent()
            block(vm)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `the screen shows the estimate and whether a run is active`() = test { vm ->
        assertEquals(actions.estimateResult, vm.state.value.estimate)
        assertFalse(vm.state.value.estimating)
        assertFalse(vm.state.value.runActive)
        actions.runActive.value = true
        runCurrent()
        assertTrue(vm.state.value.runActive)
    }

    @Test
    fun `an estimate that fails stops the spinner without a crash`() {
        actions.estimateResult = null
        test { vm ->
            assertNull(vm.state.value.estimate)
            assertFalse(vm.state.value.estimating)
        }
    }

    @Test
    fun `a backup that couldn't be checked for the saved keys says so`() {
        actions.keysRead = false
        test { vm ->
            vm.setBackupPassword("fake pass one")
            vm.backup(target)
            runCurrent()
            val result = vm.state.value.result!!
            assertEquals(R.string.settings_backup_saved_unchecked, (result.text as dev.locus.core.designsystem.UiText.Res).id)
            assertTrue(result.caution)
            assertFalse(result.failed)
        }
    }

    @Test
    fun `a backup gets the password and wipes it once saved`() = test { vm ->
        vm.setIncludeWorkspace(true)
        vm.setBackupPassword("fake pass one")
        vm.backup(target)
        runCurrent()

        assertEquals(listOf("fake pass one"), actions.backupSaw)
        assertEquals(listOf(BackupOptions(includeWorkspace = true, includeVault = false)), actions.backupOptions)
        assertTrue(wiped(actions.backupPasswords.single()))
        val result = vm.state.value.result
        assertEquals(BackupResult(UiText.Res(R.string.settings_backup_saved, formatBytes(1_536)), failed = false), result)
        assertNull(vm.state.value.backupProgress)
    }

    @Test
    fun `a backup with the keys says so`() = test { vm ->
        vm.setIncludeVault(true)
        vm.setBackupPassword("fake pass two")
        vm.backup(target)
        runCurrent()

        assertTrue(actions.backupOptions.single().includeVault)
        assertEquals(R.string.settings_backup_saved_with_keys, (vm.state.value.result?.text as UiText.Res).id)
    }

    @Test
    fun `a failed backup wipes the password and points at Storage when the disk is full`() = test { vm ->
        actions.backupFailure = IOException("write failed", IOException("No space left on device"))
        vm.setBackupPassword("fake pass three")
        vm.backup(target)
        runCurrent()

        assertTrue(wiped(actions.backupPasswords.single()))
        val result = vm.state.value.result
        assertEquals(BackupResult(UiText.Res(R.string.settings_backup_failed_no_space), failed = true, link = SettingsDestination.Storage), result)
        assertNull(vm.state.value.backupProgress)
    }

    @Test
    fun `progress shows while writing, and cancelling wipes the password`() = test { vm ->
        actions.backupGate = CompletableDeferred()
        vm.setBackupPassword("fake pass four")
        vm.backup(target)
        runCurrent()
        val progress = vm.state.value.backupProgress
        assertEquals(FakeBackupActions.PART to FakeBackupActions.WHOLE, progress?.done to progress?.total)
        assertFalse(wiped(actions.backupPasswords.single()))

        vm.cancelBackup()
        runCurrent()
        assertTrue(wiped(actions.backupPasswords.single()))
        assertNull(vm.state.value.backupProgress)
        assertEquals(BackupResult(UiText.Res(R.string.settings_backup_cancelled), failed = true), vm.state.value.result)
    }

    @Test
    fun `a cancel during the copy into the file keeps the progress until the copy is over`() = test { vm ->
        actions.copyGate = CompletableDeferred()
        vm.setBackupPassword("fake pass six")
        vm.backup(target)
        runCurrent()

        vm.cancelBackup()
        runCurrent()
        // The copy can't be stopped: the screen still shows it, so no second backup starts on the same file.
        assertNotNull(vm.state.value.backupProgress)
        assertNull(vm.state.value.result)

        actions.copyGate!!.complete(Unit)
        runCurrent()
        assertNull(vm.state.value.backupProgress)
        assertNotNull(vm.state.value.result)
    }

    @Test
    fun `a save dialog cancelled wipes the password, so it can't be used later`() = test { vm ->
        vm.setBackupPassword("fake pass five")
        val pending = assertNotNull(vm.pendingPassword())
        vm.backup(null)
        runCurrent()
        assertTrue(wiped(pending))
        assertNull(vm.pendingPassword())
        assertTrue(actions.backupPasswords.isEmpty())
        assertNull(vm.state.value.result)

        // A file picked afterwards (a stale dialog answer) has no password to write with.
        vm.backup(target)
        runCurrent()
        assertTrue(actions.backupPasswords.isEmpty())
        assertEquals(BackupResult(UiText.Res(R.string.settings_backup_password_gone), failed = true), vm.state.value.result)
    }

    @Test
    fun `without a password nothing is written`() = test { vm ->
        vm.backup(null)
        runCurrent()
        assertNull(vm.state.value.result)
        vm.backup(target)
        runCurrent()
        assertTrue(actions.backupPasswords.isEmpty())
        assertTrue(vm.state.value.result!!.failed)
    }

    @Test
    fun `a password set again replaces the first and wipes it`() = test { vm ->
        vm.setBackupPassword("fake first")
        val first = assertNotNull(vm.pendingPassword())
        vm.setBackupPassword("fake second")
        assertTrue(wiped(first))
        assertFalse(wiped(assertNotNull(vm.pendingPassword())))
        vm.backup(target)
        runCurrent()
        assertEquals(listOf("fake second"), actions.backupSaw)
    }
}
