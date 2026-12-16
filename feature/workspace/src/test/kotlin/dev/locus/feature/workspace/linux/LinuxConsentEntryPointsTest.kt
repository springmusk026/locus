package dev.locus.feature.workspace.linux

import dev.locus.core.linux.LinuxReport
import dev.locus.core.model.LinuxConsent
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import dev.locus.feature.workspace.linux.health.LinuxHealthSource
import dev.locus.feature.workspace.linux.health.LinuxHealthViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Every Workspace way to download Linux asks the install notice first (docs/design/linux-setup.md, "Consent"):
 * the Linux card's Install and Reinstall, and Linux health's Reinstall. Nothing starts until it's accepted.
 */
class LinuxConsentEntryPointsTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private val noProbe = object : LinuxHealthSource {
        override suspend fun report(): LinuxReport? = null
        override suspend fun network() = LinuxReport.Network(dnsOk = true, httpsOk = true, millis = 1)
        override suspend fun cleanCaches(): Long = 0
    }

    /** Waits for the gate's read of settings, which DataStore answers off the test's dispatcher. */
    private suspend fun settle(done: () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(10_000) { while (!done()) delay(5) }
    }

    @Test
    fun `the Linux card's Install asks first, and Not now starts nothing`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            val vm = host.add(LinuxViewModel(g.linuxSetup, g.linux, g.settingsRepository) {})
            vm.install()
            settle { vm.consent.asking.value != null }
            assertNull(g.linuxSetup.state.value.operation)
            vm.consent.dismiss()
            assertNull(g.linuxSetup.state.value.operation)

            vm.install()
            settle { vm.consent.asking.value != null }
            vm.consent.accept()
            settle { g.linuxSetup.state.value.operation != null }
            assertEquals(LinuxConsent.VERSION, g.settingsRepository.current().linuxConsentVersion)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `the Linux card's Reinstall asks first and closes no terminal until accepted`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            var closed = 0
            val vm = host.add(LinuxViewModel(g.linuxSetup, g.linux, g.settingsRepository) { closed++ })
            vm.reinstall()
            settle { vm.consent.asking.value != null }
            assertEquals(0, closed)
            assertNull(g.linuxSetup.state.value.operation)
            vm.consent.accept()
            settle { closed == 1 }
        } finally {
            host.clear()
        }
    }

    @Test
    fun `Linux health's Reinstall asks first`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            var closed = 0
            val vm = host.add(LinuxHealthViewModel(g.linux, g.linuxSetup, noProbe, g.settingsRepository) { closed++ })
            vm.reinstall()
            settle { vm.consent.asking.value != null }
            assertNotNull(vm.consent.asking.value)
            assertEquals(0, closed)
            assertNull(g.linuxSetup.state.value.operation)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `once accepted, Install goes ahead without asking`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            g.settingsRepository.acceptLinuxConsent()
            val vm = host.add(LinuxViewModel(g.linuxSetup, g.linux, g.settingsRepository) {})
            vm.install()
            settle { g.linuxSetup.state.value.operation != null }
            assertNull(vm.consent.asking.value)
        } finally {
            host.clear()
        }
    }
}
