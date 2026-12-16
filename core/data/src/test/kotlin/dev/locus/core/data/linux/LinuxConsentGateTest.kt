package dev.locus.core.data.linux

import dev.locus.core.model.LinuxConsent
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The Linux install notice: asked before the first download, remembered per version, and "Not now" downloads nothing. */
class LinuxConsentGateTest {
    private val estimate = InstallEstimate.of(setOf(LinuxPackage.Git))

    @Test
    fun `the first install asks, and only I understand runs it and is remembered`() = runTest {
        val g = TestGraph(backgroundScope)
        val gate = LinuxConsentGate<InstallEstimate>(g.settingsRepository, this)
        var installs = 0

        gate.run(estimate) { installs++ }
        runCurrent()
        assertEquals(estimate, gate.asking.value)
        assertEquals(0, installs)

        gate.accept()
        runCurrent()
        assertNull(gate.asking.value)
        assertEquals(1, installs)
        assertEquals(LinuxConsent.VERSION, g.settingsRepository.current().linuxConsentVersion)

        // Accepted: later installs go ahead without asking.
        gate.run(estimate) { installs++ }
        runCurrent()
        assertNull(gate.asking.value)
        assertEquals(2, installs)
    }

    @Test
    fun `not now downloads nothing and asks again next time`() = runTest {
        val g = TestGraph(backgroundScope)
        val gate = LinuxConsentGate<InstallEstimate>(g.settingsRepository, this)
        var installs = 0
        gate.run(estimate) { installs++ }
        runCurrent()
        gate.dismiss()
        runCurrent()
        assertNull(gate.asking.value)
        assertEquals(0, installs)
        assertEquals(0, g.settingsRepository.current().linuxConsentVersion)

        gate.run(estimate) { installs++ }
        runCurrent()
        assertNotNull(gate.asking.value)
    }

    @Test
    fun `an older accepted notice asks again`() = runTest {
        val g = TestGraph(backgroundScope)
        g.settingsRepository.acceptLinuxConsent(LinuxConsent.VERSION - 1)
        val gate = LinuxConsentGate<InstallEstimate>(g.settingsRepository, this)
        var installs = 0
        gate.run(estimate) { installs++ }
        runCurrent()
        assertNotNull(gate.asking.value)
        assertEquals(0, installs)
    }
}
