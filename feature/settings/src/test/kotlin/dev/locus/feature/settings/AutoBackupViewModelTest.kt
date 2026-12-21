package dev.locus.feature.settings

import android.net.Uri
import dev.locus.core.model.AutoBackupOutcome
import dev.locus.core.model.AutoBackupSettings
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Settings → Backup & restore → Automatic backups: turning on with a password and a folder, the password wiped
 * once saved, and every failure shown instead of lost. [dev.locus.core.data.backup.AutoBackups] does its work
 * on a real IO thread, so the tests wait for the state that work ends in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AutoBackupViewModelTest {
    @get:Rule
    val main = MainDispatcherRule(StandardTestDispatcher())

    private val host = ViewModelHost()
    private var fakes = FakeAutoBackups()
    private val folder = Uri.parse("content://example.documents/tree/Backups")

    private fun test(
        settings: AutoBackupSettings = AutoBackupSettings(),
        block: suspend TestScope.(AutoBackupViewModel) -> Unit,
    ) = runTest(main.dispatcher) {
        fakes = FakeAutoBackups(settings)
        val vm = host.add(AutoBackupViewModel(fakes.autoBackups))
        backgroundScope.launch { vm.state.collect {} }
        try {
            runCurrent()
            block(vm)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `turning on saves the password, wipes it, and keeps the folder`() = test { vm ->
        vm.setupPassword("fake auto pass")
        vm.pickedFolder(folder)
        val on = vm.state.first { it.enabled }

        assertEquals("Backups", on.folderName)
        assertEquals("fake auto pass", fakes.password.saved)
        assertTrue(wiped(fakes.password.given.single()))
        assertFalse(on.saveFailed)
    }

    @Test
    fun `a password that can't be saved is wiped, the folder is ignored, and the error stays`() = test { vm ->
        fakes.password.failSave = true
        vm.setupPassword("fake auto pass")
        vm.state.first { it.saveFailed }
        assertTrue(wiped(fakes.password.given.single()))

        // The picker answers after the failure, as it does on a phone: the error must still be there.
        vm.pickedFolder(folder)
        runCurrent()
        assertTrue(vm.state.value.saveFailed)
        assertFalse(vm.state.value.enabled)
        assertTrue(fakes.access.taken.isEmpty())
    }

    @Test
    fun `a folder whose access can't be kept says so, and the notice can be closed`() = test { vm ->
        fakes.access.grants = false
        vm.setupPassword("fake auto pass")
        vm.pickedFolder(folder)
        assertTrue(vm.state.first { it.folderRefused }.let { !it.enabled })

        vm.dismissNotices()
        assertFalse(vm.state.first { !it.folderRefused }.saveFailed)
    }

    @Test
    fun `a picker cancelled during setup forgets the saved password`() = test { vm ->
        vm.setupPassword("fake auto pass")
        fakes.data.data.first { it.setupPending }
        vm.pickedFolder(null)
        fakes.data.data.first { !it.setupPending }
        assertNull(fakes.password.saved)
        assertFalse(vm.state.value.enabled)
        assertTrue(wiped(fakes.password.given.single()))
    }

    @Test
    fun `a changed password is saved and wiped`() = test(AutoBackupSettings(lastOutcome = AutoBackupOutcome.PasswordNeeded)) { vm ->
        assertTrue(vm.state.first { it.lastOutcome != null }.lastOutcome == AutoBackupOutcome.PasswordNeeded)
        vm.changePassword("fake new pass")
        // The outcome is cleared after the password is saved and wiped.
        vm.state.first { it.lastOutcome == null }
        assertEquals("fake new pass", fakes.password.saved)
        assertTrue(wiped(fakes.password.given.single()))
    }

    @Test
    fun `a changed password that can't be saved shows the error and is still wiped`() = test { vm ->
        fakes.password.failSave = true
        vm.changePassword("fake new pass")
        vm.state.first { it.saveFailed }
        assertTrue(wiped(fakes.password.given.single()))
        assertNull(fakes.password.saved)
    }

    @Test
    fun `the schedule and the number kept show, and a full disk shows the error`() = test { vm ->
        vm.setEveryDays(AutoBackupSettings.WEEKLY)
        vm.setKeep(0)
        val s = vm.state.first { it.everyDays == AutoBackupSettings.WEEKLY && it.keep == 1 }
        assertFalse(s.saveFailed)

        fakes.data.fail = true
        vm.setKeep(5)
        assertEquals(1, vm.state.first { it.saveFailed }.keep)
    }

    @Test
    fun `turning off forgets the password and stops the schedule`() = test { vm ->
        vm.setupPassword("fake auto pass")
        vm.pickedFolder(folder)
        vm.state.first { it.enabled }
        // Scheduled just after the setting is stored: wait for it, so turning off can't race it.
        assertEquals(AutoBackupSettings.DAILY, fakes.work.scheduled.first { it != null })
        vm.turnOff()
        vm.state.first { !it.enabled }
        assertNull(fakes.password.saved)
        assertNull(fakes.work.scheduled.value)
    }

    @Test
    fun `back up now asks the schedule, and a running backup shows`() = test { vm ->
        vm.backUpNow()
        assertEquals(1, fakes.work.runs)
        fakes.work.running.value = true
        runCurrent()
        assertTrue(vm.state.value.running)
    }
}
