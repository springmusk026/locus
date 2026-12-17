package dev.locus.feature.workspace.linux

import dev.locus.core.data.linux.InstallEstimate
import dev.locus.core.data.linux.LinuxPackage
import dev.locus.core.data.linux.LinuxPanel
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** The Linux card on a phone without Linux: the install offer and its estimate follow the ticked tools. */
class LinuxViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    @Test
    fun `not installed offers Python and Git, and ticking changes the estimate`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            var closed = 0
            val vm = host.add(LinuxViewModel(g.linuxSetup, g.linux, g.settingsRepository) { closed++ })
            backgroundScope.launch { vm.uiState.collect {} }

            val offer = vm.uiState.first { it.panel is LinuxPanel.NotInstalled }
            assertEquals(setOf(LinuxPackage.Python, LinuxPackage.Git), offer.selected)
            assertEquals(InstallEstimate.of(offer.selected), assertIs<LinuxPanel.NotInstalled>(offer.panel).estimate)

            vm.toggle(LinuxPackage.Python)
            val gitOnly = vm.uiState.first { it.selected == setOf(LinuxPackage.Git) }
            assertEquals(InstallEstimate.of(setOf(LinuxPackage.Git)), assertIs<LinuxPanel.NotInstalled>(gitOnly.panel).estimate)
            assertEquals(0, closed)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `Reinstall opens a sheet that reads what's kept first, and Cancel closes it without downloading`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            val vm = host.add(LinuxViewModel(g.linuxSetup, g.linux, g.settingsRepository) {})
            backgroundScope.launch { vm.uiState.collect {} }

            vm.askUpdate(update = false)
            // Nothing installed here, so nothing to put back; the sheet still says what's kept.
            val open = vm.uiState.first { it.updateSheet?.preview != null }.updateSheet!!
            assertEquals(false, open.update)
            assertEquals(emptyList(), open.preview!!.packages)
            vm.dismissUpdateSheet()
            assertNull(vm.uiState.first { it.updateSheet == null }.updateSheet)
            assertNull(g.linuxSetup.state.value.operation)
        } finally {
            host.clear()
        }
    }
}
