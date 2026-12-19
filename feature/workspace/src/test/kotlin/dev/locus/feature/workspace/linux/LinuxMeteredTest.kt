package dev.locus.feature.workspace.linux

import dev.locus.core.data.linux.LinuxOps
import dev.locus.core.data.linux.LinuxSetup
import dev.locus.core.data.linux.LinuxUpdateReport
import dev.locus.core.data.linux.MeteredDownload
import dev.locus.core.data.linux.MissingPackage
import dev.locus.core.data.linux.ReinstallFailure
import dev.locus.core.data.linux.ReinstallProblem
import dev.locus.core.data.network.NetworkMetering
import dev.locus.core.linux.CommandResult
import dev.locus.core.linux.LinuxInventory
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.linux.SystemCarry
import dev.locus.core.linux.UpdatePlan
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import dev.locus.core.testing.readyWithoutShell
import dev.locus.feature.workspace.linux.health.LinuxPackagesSource
import dev.locus.feature.workspace.linux.health.LinuxPackagesViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Everything that downloads packages again asks first on a metered connection (docs/design/linux-setup.md,
 * "Updates keep your home"): the card's Update, Reinstall, Finish and Try again, and the packages
 * screen's Reinstall. Not now runs nothing; an unmetered network goes straight on to the install notice.
 */
class LinuxMeteredTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private val metered = NetworkMetering { true }

    /** Linux with apk answering from [installed]; [renamed] packages aren't in the release. */
    private class FakeOps : LinuxOps {
        override val status = MutableStateFlow<LinuxStatus>(LinuxStatus.Ready)
        val installed = mutableSetOf<String>()
        val renamed = mutableSetOf<String>()
        val commands = mutableListOf<String>()
        var world = listOf("htop", "ripgrep")
        var journal: SystemCarry.Journal? = null
        var kept: SystemCarry.Journal? = null

        /** When set, apk add waits here, so a test can look at a reinstall while it runs. */
        var apkGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

        /** What packages provide, as apk's database lists it. */
        val provides = mutableMapOf<String, List<String>>()
        override val updateAvailable = false

        override suspend fun ensureInstalled() = Unit
        override suspend fun run(command: String, timeoutMs: Long, maxChars: Int): CommandResult {
            commands += command
            val names = command.removePrefix("apk add --no-progress ").split(" ").map { it.removeSurrounding("'") }
            return when {
                command.startsWith("apk info") -> CommandResult(0, "", timedOut = false, truncated = false)
                command == "apk update" -> CommandResult(0, "OK", timedOut = false, truncated = false)
                command.startsWith("install-agent") -> CommandResult(0, "OK", timedOut = false, truncated = false)
                else -> apkAdd(names)
            }
        }

        private suspend fun apkAdd(names: List<String>): CommandResult {
            apkGate?.await()
            return when {
                names.any { it in renamed } -> CommandResult(1, "ERROR: unable to select packages:\n  ${names.first { it in renamed }} (no such package):", timedOut = false, truncated = false)
                else -> CommandResult(0, "OK", timedOut = false, truncated = false).also { installed += names }
            }
        }
        override suspend fun uninstall() = Unit
        override suspend fun repair() = "3.24.3"
        override suspend fun planUpdate() = UpdatePlan("3.24.3", "3.24.3", world, emptyList())
        override suspend fun replaceSystem(plan: SystemCarry.Journal) = error("no update here")
        override fun updateJournal() = journal
        override fun saveUpdateJournal(journal: SystemCarry.Journal?) {
            this.journal = journal
        }
        override fun keptUpdateJournal() = kept
        override fun saveKeptUpdateJournal(journal: SystemCarry.Journal?) {
            kept = journal
        }
    }

    private class Source(private val ops: FakeOps) : LinuxPackagesSource {
        val removed = mutableListOf<String>()
        var upgradeChecks = 0

        /** When set, uninstall waits here. */
        var uninstallGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        override suspend fun packages() = (LinuxInventory.BASE_SYSTEM + ops.installed).map { LinuxInventory.Package(it, "1-r0", explicit = true, provides = ops.provides[it].orEmpty()) }
        override suspend fun upgrades(): List<LinuxInventory.Upgrade> {
            upgradeChecks++
            return emptyList()
        }
        override suspend fun uninstall(name: String) {
            uninstallGate?.await()
            removed += name
            ops.installed -= name
        }
    }

    /** Waits for the consent gate's read of settings, which DataStore answers off the test's dispatcher. */
    private suspend fun settle(done: () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(10_000) { while (!done()) delay(5) }
    }

    private fun TestScope.packages(g: TestGraph, ops: FakeOps, metering: NetworkMetering): Pair<LinuxPackagesViewModel, LinuxSetup> {
        g.linux.readyWithoutShell()
        val setup = LinuxSetup(ops, backgroundScope as CoroutineScope, background = null)
        val vm = host.add(LinuxPackagesViewModel(g.linux, Source(ops), setup, g.settingsRepository, metering, filtering = main.dispatcher))
        backgroundScope.launch { vm.uiState.collect {} }
        return vm to setup
    }

    @Test
    fun `the packages screen's Reinstall asks on a metered connection, and Not now runs nothing`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            g.settingsRepository.acceptLinuxConsent()
            val ops = FakeOps()
            val (vm, setup) = packages(g, ops, metered)
            assertEquals(listOf("htop", "ripgrep"), vm.uiState.first { it.missing.packages.isNotEmpty() }.missing.packages.map { it.name })

            vm.reinstallAll()
            assertEquals(MeteredDownload(MeteredDownload.Kind.Packages, 2), vm.metered.asking.value)
            vm.metered.dismiss()
            runCurrent()
            assertNull(vm.metered.asking.value)
            assertTrue(ops.commands.isEmpty(), "Not now downloads nothing")
            assertNull(setup.state.value.reinstall)

            vm.reinstall("htop")
            assertEquals(MeteredDownload(MeteredDownload.Kind.Packages, 1), vm.metered.asking.value)
            vm.metered.accept()
            settle { setup.state.value.reinstall != null }
            runCurrent()
            assertEquals(setOf("htop"), ops.installed)
            assertEquals(listOf("ripgrep"), vm.uiState.first { it.missing.packages.size == 1 }.missing.packages.map { it.name })
        } finally {
            host.clear()
        }
    }

    @Test
    fun `unmetered, the packages screen's Reinstall goes to the install notice, and a failure keeps its row with why`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            val ops = FakeOps().apply { renamed += "ripgrep" }
            val (vm, setup) = packages(g, ops, NetworkMetering.Unmetered)
            vm.uiState.first { it.missing.packages.size == 2 }

            vm.reinstallAll()
            assertNull(vm.metered.asking.value)
            settle { vm.consent.asking.value != null }
            assertTrue(ops.commands.isEmpty(), "nothing before the notice is accepted")
            vm.consent.accept()
            settle { setup.state.value.reinstall != null }
            runCurrent()
            assertEquals(setOf("htop"), ops.installed)
            val left = vm.uiState.first { it.missing.packages.size == 1 && !it.missing.running }.missing
            assertEquals(listOf(MissingPackage("ripgrep", ReinstallFailure("ripgrep", ReinstallProblem.Missing))), left.packages)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `the card's Reinstall asks on a metered connection before the install notice, and Not now starts nothing`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            var closed = 0
            val vm = host.add(LinuxViewModel(g.linuxSetup, g.linux, g.settingsRepository, metering = metered) { closed++ })
            vm.reinstall()
            val ask = assertNotNull(vm.metered.asking.value)
            assertTrue(ask.kind == MeteredDownload.Kind.Reinstall || ask.kind == MeteredDownload.Kind.Update)
            vm.metered.dismiss()
            runCurrent()
            assertNull(vm.consent.asking.value)
            assertNull(g.linuxSetup.state.value.operation)
            assertEquals(0, closed)

            vm.reinstall()
            vm.metered.accept()
            settle { vm.consent.asking.value != null }
            assertNull(g.linuxSetup.state.value.operation)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `unmetered, the card's Reinstall doesn't ask about the network`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            val vm = host.add(LinuxViewModel(g.linuxSetup, g.linux, g.settingsRepository, metering = NetworkMetering.Unmetered) {})
            vm.reinstall()
            assertNull(vm.metered.asking.value)
            settle { vm.consent.asking.value != null }
        } finally {
            host.clear()
        }
    }

    @Test
    fun `Finish and Try again ask on a metered connection, and Try again installs only the failed packages`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            g.settingsRepository.acceptLinuxConsent()
            val ops = FakeOps().apply {
                world = emptyList()
                installed += "git"
                journal = SystemCarry.Journal(
                    "s", "3.24.3", "3.25.0", SystemCarry.Step.DONE,
                    packages = listOf("git", "oldpkg"), agents = listOf("claude-acp"), done = listOf("git"),
                    failed = mapOf("oldpkg" to "missing", "agent:claude-acp" to "npm ERR!"),
                )
            }
            val setup = LinuxSetup(ops, backgroundScope as CoroutineScope, background = null)
            runCurrent()
            val report: LinuxUpdateReport = assertNotNull(setup.state.value.update)
            assertEquals(listOf("oldpkg"), report.failedPackages, "agents aren't retried here")
            val vm = host.add(LinuxViewModel(setup, g.linux, g.settingsRepository, metering = metered) {})

            vm.updates.finish()
            assertEquals(MeteredDownload.Kind.Packages, vm.metered.asking.value?.kind)
            vm.metered.dismiss()

            vm.updates.tryAgain()
            assertEquals(MeteredDownload(MeteredDownload.Kind.Packages, 1), vm.metered.asking.value)
            vm.metered.dismiss()
            runCurrent()
            assertTrue(ops.commands.isEmpty(), "Not now downloads nothing")

            vm.updates.tryAgain()
            vm.metered.accept()
            settle { setup.state.value.reinstall != null }
            runCurrent()
            assertEquals(listOf("apk add --no-progress 'oldpkg'"), ops.commands.filter { it.startsWith("apk add") })
            assertEquals(emptyList(), setup.state.value.update?.failedPackages)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `Finish words packages and agents apart`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            val ops = FakeOps().apply {
                journal = SystemCarry.Journal("s", "3.24.3", "3.25.0", SystemCarry.Step.REINSTALLING, packages = listOf("git", "htop", "jq"), agents = listOf("claude-acp"), done = listOf("jq"))
            }
            val setup = LinuxSetup(ops, backgroundScope as CoroutineScope, background = null)
            runCurrent()
            val vm = host.add(LinuxViewModel(setup, g.linux, g.settingsRepository, metering = metered) {})
            vm.updates.finish()
            assertEquals(MeteredDownload(MeteredDownload.Kind.Packages, packages = 2, agents = 1), vm.metered.asking.value)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `Linux health's Reinstall asks on a metered connection, and Not now starts nothing`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            var closed = 0
            val noProbe = object : dev.locus.feature.workspace.linux.health.LinuxHealthSource {
                override suspend fun report(): dev.locus.core.linux.LinuxReport? = null
                override suspend fun network() = dev.locus.core.linux.LinuxReport.Network(dnsOk = true, httpsOk = true, millis = 1)
                override suspend fun cleanCaches(): Long = 0
            }
            val vm = host.add(dev.locus.feature.workspace.linux.health.LinuxHealthViewModel(g.linux, g.linuxSetup, noProbe, g.settingsRepository, metered) { closed++ })
            vm.reinstall()
            settle { vm.metered.asking.value != null }
            val ask = vm.metered.asking.value!!
            assertTrue(ask.kind == MeteredDownload.Kind.Reinstall || ask.kind == MeteredDownload.Kind.Update)
            vm.metered.dismiss()
            runCurrent()
            assertNull(vm.consent.asking.value)
            assertNull(g.linuxSetup.state.value.operation)
            assertEquals(0, closed)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `apk commands on the Packages screen never overlap`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            g.settingsRepository.acceptLinuxConsent()
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val ops = FakeOps().apply { installed += "git"; renamed += "ripgrep"; apkGate = gate }
            g.linux.readyWithoutShell()
            val setup = LinuxSetup(ops, backgroundScope as CoroutineScope, background = null)
            val source = Source(ops)
            val vm = host.add(LinuxPackagesViewModel(g.linux, source, setup, g.settingsRepository, NetworkMetering.Unmetered, filtering = main.dispatcher))
            backgroundScope.launch { vm.uiState.collect {} }
            vm.uiState.first { it.missing.packages.size == 2 }

            // A reinstall runs: uninstall and the update check wait.
            vm.reinstallAll()
            settle { setup.state.value.running }
            runCurrent()
            assertTrue(vm.uiState.first { it.missing.running }.apkBusy)
            vm.uninstall("git")
            vm.checkUpgrades()
            runCurrent()
            assertEquals(emptyList(), source.removed)
            assertEquals(0, source.upgradeChecks)
            gate.complete(Unit)
            runCurrent()
            vm.uiState.first { !it.missing.running && it.missing.packages.map { p -> p.name } == listOf("ripgrep") }

            // An uninstall runs: Reinstall and the update check wait.
            val removing = kotlinx.coroutines.CompletableDeferred<Unit>()
            source.uninstallGate = removing
            vm.uninstall("git")
            assertTrue(vm.uiState.first { it.uninstalling == "git" }.missing.blocked)
            val before = ops.commands.size
            vm.reinstall("ripgrep")
            vm.reinstallAll()
            vm.checkUpgrades()
            runCurrent()
            assertEquals(before, ops.commands.size, "no apk command starts beside the uninstall")
            assertEquals(0, source.upgradeChecks)
            assertNull(vm.metered.asking.value)
            removing.complete(Unit)
            runCurrent()
            assertEquals(listOf("git"), source.removed)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a world entry another package provides isn't missing`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            // `apk add pkgconfig` installed pkgconf; world keeps the name asked for.
            val ops = FakeOps().apply { world = listOf("pkgconfig", "htop"); installed += "pkgconf"; provides["pkgconf"] = listOf("pkgconfig", "cmd:pkg-config") }
            val (vm, _) = packages(g, ops, NetworkMetering.Unmetered)
            assertEquals(listOf("htop"), vm.uiState.first { it.missing.packages.isNotEmpty() }.missing.packages.map { it.name })
        } finally {
            host.clear()
        }
    }

    @Test
    fun `an older listing can't land after a newer one`() = runTest {
        try {
            val g = TestGraph(backgroundScope)
            g.linux.readyWithoutShell()
            val first = kotlinx.coroutines.CompletableDeferred<Unit>()
            var calls = 0
            val source = object : LinuxPackagesSource {
                override suspend fun packages(): List<LinuxInventory.Package> {
                    calls++
                    if (calls == 1) {
                        first.await()
                        return listOf(LinuxInventory.Package("old", "1-r0", explicit = true))
                    }
                    return listOf(LinuxInventory.Package("new", "1-r0", explicit = true))
                }
                override suspend fun upgrades() = emptyList<LinuxInventory.Upgrade>()
                override suspend fun uninstall(name: String) = Unit
            }
            val setup = LinuxSetup(FakeOps(), backgroundScope as CoroutineScope, background = null)
            val vm = host.add(LinuxPackagesViewModel(g.linux, source, setup, g.settingsRepository, NetworkMetering.Unmetered, filtering = main.dispatcher))
            val seen = mutableListOf<List<String>>()
            backgroundScope.launch { vm.uiState.collect { st -> st.packages?.let { seen += it.map { p -> p.name } } } }
            runCurrent()
            vm.load()
            vm.uiState.first { it.packages?.map { p -> p.name } == listOf("new") }
            first.complete(Unit)
            runCurrent()
            assertEquals(listOf("new"), vm.uiState.value.packages?.map { it.name })
            assertTrue(seen.none { "old" in it }, "the first listing was cancelled")
        } finally {
            host.clear()
        }
    }
}
