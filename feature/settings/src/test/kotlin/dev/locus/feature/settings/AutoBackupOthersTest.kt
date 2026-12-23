package dev.locus.feature.settings

import dev.locus.core.data.backup.recordedIn
import dev.locus.core.model.AutoBackupSettings
import dev.locus.core.testing.MainDispatcherRule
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Settings → Automatic backups shows the folder's automatic backups this phone has no record of (#861), and
 * counting them too records exactly what the sheet was opened with. The listing runs on IO, so the tests wait
 * for the state it ends in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AutoBackupOthersTest {
    @get:Rule
    val main = MainDispatcherRule(StandardTestDispatcher())

    private val uri = "content://example.documents/tree/Backups"
    private val older = listOf("locus-auto-20251229-000000.locusbackup", "locus-auto-20251230-000000.locusbackup")
    private val mine = "locus-auto-20251231-000000.locusbackup"

    private fun test(block: suspend TestScope.(AutoBackupViewModel, FakeAutoBackups) -> Unit) = runTest(main.dispatcher) {
        val fakes = FakeAutoBackups(AutoBackupSettings(enabled = true, folderUri = uri, folderName = "Backups", keep = 3, recorded = mapOf(uri to listOf(mine))))
        fakes.folder.files += older + mine + "locus-2025-12-31.locusbackup"
        val vm = main.own(AutoBackupViewModel(fakes.autoBackups))
        backgroundScope.launch { vm.state.collect {} }
        runCurrent()
        block(vm, fakes)
    }

    @Test
    fun `older automatic backups show, and counting them records what the sheet was opened with`() = test { vm, fakes ->
        assertEquals(2, vm.state.first { it.otherBackups > 0 }.otherBackups)
        vm.others.ask()
        assertEquals(2, vm.state.first { it.askingOthers != null }.askingOthers)
        // While the sheet is open, one more appears and one of the listed goes.
        fakes.folder.files += "locus-auto-20251201-000000.locusbackup"
        fakes.folder.files -= older[0]
        vm.others.confirm()
        val counted = fakes.data.data.first { it.recordedIn(uri).size > 1 }
        assertEquals(setOf(older[1], mine), counted.recordedIn(uri))
        // Nothing is deleted when confirming.
        assertTrue("locus-auto-20251201-000000.locusbackup" in fakes.folder.files && older[1] in fakes.folder.files)
        // Listed again: only the one that came meanwhile is left alone.
        val after = vm.state.first { it.otherBackups == 1 }
        assertNull(after.askingOthers)
    }

    @Test
    fun `closing the sheet records nothing`() = test { vm, fakes ->
        vm.state.first { it.otherBackups == 2 }
        vm.others.ask()
        vm.state.first { it.askingOthers == 2 }
        vm.others.dismiss()
        assertNull(vm.state.first { it.askingOthers == null }.askingOthers)
        assertEquals(setOf(mine), fakes.data.value.recordedIn(uri))
    }

    @Test
    fun `a folder that can't be listed shows nothing extra`() = test { vm, fakes ->
        vm.state.first { it.otherBackups == 2 }
        fakes.folder.lost = true
        // A run ending lists the folder again.
        fakes.work.running.value = true
        runCurrent()
        fakes.work.running.value = false
        assertEquals(0, vm.state.first { !it.running && it.otherBackups == 0 }.otherBackups)
        vm.others.ask()
        runCurrent()
        assertNull(vm.state.value.askingOthers)
    }
}
