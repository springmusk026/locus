package dev.locus.feature.settings

import android.net.Uri
import dev.locus.core.data.backup.RecoveryCopy
import dev.locus.core.data.backup.RecoveryCopyMissingException
import dev.locus.core.data.backup.RecoveryCopyNotSavedException
import dev.locus.core.data.backup.RecoveryCopyTargetNotEmptyException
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
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The earlier backups Locus kept after a failed manual backup couldn't put them back (#768): shown while there are
 * any, saved to a file the user picks (a save that couldn't be checked fails and keeps the copy), deleted only after
 * the user confirms.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupViewModelRecoveryTest {
    @get:Rule
    val main = MainDispatcherRule(StandardTestDispatcher())

    private val host = ViewModelHost()
    private val actions = FakeBackupActions()
    private val target = Uri.parse("content://example.documents/locus-recovered.locusbackup")
    private val older = RecoveryCopy("1767225600000.locusbackup", bytes = 2_048, keptAt = 1_767_225_600_000)
    private val newer = RecoveryCopy("1767312000000.locusbackup", bytes = 4_096, keptAt = 1_767_312_000_000)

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
    fun `kept copies are shown while there are any, and not otherwise`() = test { vm ->
        assertEquals(emptyList(), vm.state.value.recovery.copies)
        // A manual backup that ended kept one: the manager's list says so, and the screen follows it.
        actions.recovery.value = listOf(newer, older)
        runCurrent()
        assertEquals(listOf(newer, older), vm.state.value.recovery.copies)
        actions.recovery.value = emptyList()
        runCurrent()
        assertEquals(emptyList(), vm.state.value.recovery.copies)
    }

    @Test
    fun `a save writes the copy to the picked file, says so, and keeps the copy`() = test { vm ->
        actions.recovery.value = listOf(newer)
        runCurrent()
        val gate = CompletableDeferred<Unit>().also { actions.recoverySaveGate = it }

        vm.saveRecoveryCopy(newer.name, target)
        runCurrent()
        // While it runs: both buttons are off and the row says it is saving.
        assertEquals(RecoveryWork(newer.name, deleting = false), vm.state.value.recovery.working)
        assertTrue(vm.state.value.recovery.busy)

        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(newer.name to target), actions.recoverySaves)
        assertNull(vm.state.value.recovery.working)
        assertEquals(BackupResult(UiText.Res(R.string.settings_backup_recovery_saved), failed = false), vm.state.value.recovery.result)
        assertEquals(emptyList(), actions.recoveryDeletes)
        assertEquals(listOf(newer), vm.state.value.recovery.copies)
    }

    @Test
    fun `a save whose file came out a different length is reported as failed and the copy is kept`() = test { vm ->
        actions.recovery.value = listOf(newer)
        runCurrent()
        actions.recoverySaveFailure = RecoveryCopyNotSavedException("The saved file holds 10 bytes, not 4096")

        vm.saveRecoveryCopy(newer.name, target)
        runCurrent()

        assertEquals(BackupResult(UiText.Res(R.string.settings_backup_recovery_save_failed), failed = true), vm.state.value.recovery.result)
        assertNull(vm.state.value.recovery.working)
        assertEquals(emptyList(), actions.recoveryDeletes)
        assertEquals(listOf(newer), vm.state.value.recovery.copies)
    }

    @Test
    fun `a cancelled save dialog does nothing`() = test { vm ->
        actions.recovery.value = listOf(newer)
        runCurrent()

        vm.saveRecoveryCopy(newer.name, null)
        runCurrent()

        assertEquals(emptyList(), actions.recoverySaves)
        assertEquals(RecoveryUiState(copies = listOf(newer)), vm.state.value.recovery)
    }

    @Test
    fun `delete asks first, then deletes the copy and says so`() = test { vm ->
        actions.recovery.value = listOf(newer, older)
        runCurrent()

        vm.askDeleteRecoveryCopy(older)
        runCurrent()
        assertEquals(older, vm.state.value.recovery.confirmDelete)
        assertEquals(emptyList(), actions.recoveryDeletes)

        vm.confirmDeleteRecoveryCopy()
        runCurrent()
        assertEquals(listOf(older), actions.recoveryDeletes)
        assertNull(vm.state.value.recovery.confirmDelete)
        assertNull(vm.state.value.recovery.working)
        assertEquals(listOf(newer), vm.state.value.recovery.copies)
        assertEquals(BackupResult(UiText.Res(R.string.settings_backup_recovery_deleted), failed = false), vm.state.value.recovery.result)
    }

    @Test
    fun `a delete the user backs out of keeps the copy`() = test { vm ->
        actions.recovery.value = listOf(newer)
        runCurrent()

        vm.askDeleteRecoveryCopy(newer)
        vm.cancelDeleteRecoveryCopy()
        runCurrent()
        // Confirming now has nothing to confirm.
        vm.confirmDeleteRecoveryCopy()
        runCurrent()

        assertEquals(emptyList(), actions.recoveryDeletes)
        assertEquals(RecoveryUiState(copies = listOf(newer)), vm.state.value.recovery)
    }

    @Test
    fun `a delete that fails says so and the copy stays`() = test { vm ->
        actions.recovery.value = listOf(newer)
        runCurrent()
        actions.recoveryDeleteFailure = java.io.IOException("EACCES")

        vm.askDeleteRecoveryCopy(newer)
        vm.confirmDeleteRecoveryCopy()
        runCurrent()

        assertEquals(BackupResult(UiText.Res(R.string.settings_backup_recovery_delete_failed), failed = true), vm.state.value.recovery.result)
        assertEquals(listOf(newer), vm.state.value.recovery.copies)
    }

    @Test
    fun `nothing else starts while a save runs`() = test { vm ->
        actions.recovery.value = listOf(newer, older)
        runCurrent()
        val gate = CompletableDeferred<Unit>().also { actions.recoverySaveGate = it }
        vm.saveRecoveryCopy(newer.name, target)
        runCurrent()

        vm.saveRecoveryCopy(older.name, target)
        vm.askDeleteRecoveryCopy(older)
        runCurrent()
        assertEquals(listOf(newer.name to target), actions.recoverySaves)
        assertNull(vm.state.value.recovery.confirmDelete)
        gate.complete(Unit)
    }

    @Test
    fun `a picked file that already holds something is refused and the user told it wasn't changed`() = test { vm ->
        actions.recovery.value = listOf(newer)
        runCurrent()
        actions.recoverySaveFailure = RecoveryCopyTargetNotEmptyException()

        vm.saveRecoveryCopy(newer.name, target)
        runCurrent()

        assertEquals(BackupResult(UiText.Res(R.string.settings_backup_recovery_save_not_empty), failed = true), vm.state.value.recovery.result)
        assertEquals(listOf(newer), vm.state.value.recovery.copies)
    }

    @Test
    fun `a location that refuses the file says nothing was written`() = test { vm ->
        actions.recovery.value = listOf(newer)
        runCurrent()
        actions.recoverySaveFailure = java.io.IOException("This location can't replace a file's contents")

        vm.saveRecoveryCopy(newer.name, target)
        runCurrent()

        assertEquals(BackupResult(UiText.Res(R.string.settings_backup_recovery_save_not_written), failed = true), vm.state.value.recovery.result)
    }

    /**
     * Locus was closed while the save dialog was open: the new process gets the picked file before the list of kept
     * copies has been read. The save still goes ahead, by name, instead of being dropped with an empty file left.
     */
    @Test
    fun `a save dialog that outlived Locus still saves before the list has loaded`() {
        actions.recovery.value = emptyList()
        test { vm ->
            assertEquals(emptyList(), vm.state.value.recovery.copies)

            vm.saveRecoveryCopy(newer.name, target)
            runCurrent()

            assertEquals(listOf(newer.name to target), actions.recoverySaves)
            assertEquals(BackupResult(UiText.Res(R.string.settings_backup_recovery_saved), failed = false), vm.state.value.recovery.result)
        }
    }

    /** The dialog's copy wasn't remembered, or was deleted meanwhile: the manager refuses it and the user is told. */
    @Test
    fun `a save for a copy that isn't there says so`() = test { vm ->
        actions.recoverySaveFailure = RecoveryCopyMissingException("")

        vm.saveRecoveryCopy(null, target)
        runCurrent()

        assertEquals(listOf("" to target), actions.recoverySaves)
        assertEquals(BackupResult(UiText.Res(R.string.settings_backup_recovery_save_missing), failed = true), vm.state.value.recovery.result)
    }

    @Test
    fun `a list that can't be read leaves the rest of the page working`() {
        actions.recoveryListFailure = java.io.IOException("EACCES")
        test { vm ->
            assertEquals(RecoveryUiState(), vm.state.value.recovery)
            assertEquals(actions.estimateResult, vm.state.value.estimate)
        }
    }

    @Test
    fun `the save dialog suggests a name with the day the copy was kept`() {
        assertEquals("locus-recovered-2026-01-02.locusbackup", recoveredFileName(newer, ZoneOffset.UTC))
    }
}
