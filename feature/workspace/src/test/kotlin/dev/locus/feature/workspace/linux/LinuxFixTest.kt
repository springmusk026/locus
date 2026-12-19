package dev.locus.feature.workspace.linux

import dev.locus.core.data.linux.LinuxPackage
import dev.locus.core.data.linux.PackageReinstallRun
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.model.FixRequest
import dev.locus.feature.workspace.linux.health.serviceFixRequest
import dev.locus.feature.workspace.terminal.TerminalDraft
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the Linux card, Linux health and the terminal hand to "Fix with …" (docs/design/fix-with-agent.md). */
class LinuxFixTest {
    @Test
    fun `Linux that couldn't be installed is a setup failure with the card's reason`() {
        val r = LinuxFix.setupFailed("Linux couldn't be installed", "The download was cut off.")
        assertEquals(FixRequest.Kind.LINUX_SETUP, r.kind)
        assertEquals("The download was cut off.", r.log)
        assertNull(r.command)
    }

    @Test
    fun `tools that failed to install give their apk add and each one's output`() {
        val r = LinuxFix.operationFailed(
            "1 of 2 tools didn't install",
            "1 of 2 tools didn't install",
            mapOf(LinuxPackage.Node to "apk exited with code 1\nERROR: unable to select packages: nodejs"),
        )
        assertEquals(FixRequest.Kind.PACKAGES, r.kind)
        assertEquals("apk add --no-progress nodejs npm", r.command)
        assertTrue("Node.js: apk exited with code 1\nERROR: unable to select packages: nodejs" in r.log)
        assertTrue(r.log.startsWith("1 of 2 tools didn't install"))
    }

    @Test
    fun `a package reinstall that went wrong names the apk packages that didn't come back`() {
        val partial = PackageReinstallRun(listOf("ripgrep", "postgresql15", "htop"), running = false, done = setOf("ripgrep"), failed = mapOf("postgresql15" to "missing", "htop" to "ERROR: htop: BAD signature"))
        val r = LinuxFix.packagesFailed("Couldn't install again", "2 of 3 packages couldn't be installed again.", LinuxFix.notBack(partial))
        assertEquals(FixRequest.Kind.PACKAGES, r.kind)
        assertEquals("apk add --no-progress postgresql15 htop", r.command)
        assertTrue("postgresql15: no such package in this Alpine release" in r.log)
        assertTrue("htop: ERROR: htop: BAD signature" in r.log)

        // Offline: nothing was tried, so every package not back is named.
        val offline = PackageReinstallRun(listOf("ripgrep", "htop"), running = false, error = EngineText.Plain("unreachable"))
        assertEquals("apk add --no-progress ripgrep htop", LinuxFix.packagesFailed("x", "Couldn't reach Alpine", LinuxFix.notBack(offline)).command)
        assertEquals(emptyMap(), LinuxFix.notBack(PackageReinstallRun(listOf("a"), running = false, done = setOf("a"))))
        assertEquals(emptyMap(), LinuxFix.notBack(PackageReinstallRun(listOf("a"))), "nothing while it runs")
    }

    @Test
    fun `an error with no tool failing is about Linux itself`() {
        val r = LinuxFix.operationFailed("Repair failed", "Repair failed: no space left", emptyMap())
        assertEquals(FixRequest.Kind.LINUX_SETUP, r.kind)
        assertNull(r.command)
        assertEquals("Repair failed: no space left", r.log)
    }

    @Test
    fun `a crashed service hands over its command and exit code, and its log is read later`() {
        val s = LinuxEnvironment.ServiceStatus("price-bot", "python3 scrape_prices.py", running = false, lostOnRestart = false, startedAt = 0, exitCode = 1)
        val r = serviceFixRequest(s, "price-bot: Crashed, exit code 1")
        assertEquals(FixRequest.Kind.SERVICE, r.kind)
        assertEquals("python3 scrape_prices.py", r.command)
        assertEquals(1, r.exitCode)
        assertEquals(s.id, r.serviceId)
        assertEquals("", r.log)
    }

    @Test
    fun `the terminal's selection is the log, with the exit status of an ended shell`() {
        val r = TerminalDraft.fixRequest("A command I ran", "make: *** [all] Error 2", exitStatus = 2)
        assertEquals(FixRequest.Kind.TERMINAL, r.kind)
        assertEquals("make: *** [all] Error 2", r.log)
        assertEquals(2, r.exitCode)
    }
}
