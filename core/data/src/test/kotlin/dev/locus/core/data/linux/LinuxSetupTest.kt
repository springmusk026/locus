package dev.locus.core.data.linux

import dev.locus.core.data.R
import dev.locus.core.linux.CommandResult
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.linux.SystemCarry
import dev.locus.core.linux.UpdatePlan
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The shared install use case: install, packages, failures, cancel, repair, remove, and the job hand-off. */
class LinuxSetupTest {

    /** Linux as LinuxSetup sees it: installs on request, answers apk commands from [installed]. */
    private class FakeLinux(initial: LinuxStatus = LinuxStatus.NotInstalled) : LinuxOps {
        override val status = MutableStateFlow(initial)
        val installed = mutableSetOf<String>()
        val commands = mutableListOf<String>()
        var installError: Exception? = null
        var updateFails = false
        var failingApk: String? = null
        var repairError: Exception? = null

        /** What the user added with apk (the world diff), and what the new release no longer has. */
        var world = listOf<String>()
        val missing = mutableSetOf<String>()
        var journal: SystemCarry.Journal? = null
        var kept: SystemCarry.Journal? = null

        /** apk add of these finds the database locked by another apk. */
        val locked = mutableSetOf<String>()

        /** When set, reading what an update would carry over throws it. */
        var planError: Throwable? = null
        var replaceError: Exception? = null
        var replaced = 0
        override var updateAvailable = false

        /** When set, apk add waits here (a long reinstall), so a test can cancel it. */
        var apkGate: CompletableDeferred<Unit>? = null

        /** When set, ensureInstalled waits here, so a test can look at (or cancel) a run in progress. */
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun ensureInstalled() {
            status.value = LinuxStatus.Installing("Downloading Alpine Linux 3.24.3", 0.5f)
            gate?.await()
            installError?.let { status.value = LinuxStatus.Failed(it.message!!); throw it }
            status.value = LinuxStatus.Ready
        }

        override suspend fun run(command: String, timeoutMs: Long, maxChars: Int): CommandResult {
            commands += command
            return when {
                command.startsWith("apk info") -> CommandResult(0, installed.joinToString("\n") { "ok:$it" }, timedOut = false, truncated = false)
                command == "apk update" -> CommandResult(if (updateFails) 1 else 0, "fetch failed", timedOut = false, truncated = false)
                command.startsWith("apk add") -> {
                    apkGate?.await()
                    val names = command.removePrefix("apk add --no-progress ").split(" ").map { it.removeSurrounding("'") }
                    when {
                        names.any { it in locked } -> CommandResult(99, "ERROR: Unable to lock database: temporarily unavailable\nERROR: Failed to open apk database: temporarily unavailable", timedOut = false, truncated = false)
                        failingApk in names -> CommandResult(1, "ERROR: unable to select packages", timedOut = false, truncated = false)
                        names.any { it in missing } -> CommandResult(1, "ERROR: unable to select packages:\n  ${names.first { it in missing }} (no such package):\n    required by: world", timedOut = false, truncated = false)
                        else -> CommandResult(0, "OK", timedOut = false, truncated = false).also { installed += names }
                    }
                }
                command.startsWith("install-agent ") -> CommandResult(if ("broken" in command) 1 else 0, "done", timedOut = false, truncated = false)
                else -> error("unexpected command $command")
            }
        }

        override suspend fun uninstall() {
            installed.clear()
            status.value = LinuxStatus.NotInstalled
        }

        override suspend fun repair(): String {
            repairError?.let { throw it }
            return "3.24.3"
        }

        override suspend fun planUpdate() = planError?.let { throw it } ?: UpdatePlan("3.24.3", if (updateAvailable) "3.25.0" else "3.24.3", world, listOf("etc", "usr/local"))

        override suspend fun replaceSystem(plan: SystemCarry.Journal): SystemCarry.Journal {
            status.value = LinuxStatus.Installing("Downloading Alpine Linux 3.25.0", 0.5f)
            gate?.await()
            replaceError?.let { status.value = LinuxStatus.Ready; throw it }
            replaced++
            // A new system: packages are gone until they're installed again; the home folder isn't the fake's business.
            installed.clear()
            updateAvailable = false
            status.value = LinuxStatus.Ready
            return plan.copy(step = SystemCarry.Step.REINSTALLING, backup = "/root/locus-backup/${plan.stamp}", backedUp = listOf("etc", "usr/local")).also { journal = it }
        }

        override fun updateJournal() = journal

        override fun saveUpdateJournal(journal: SystemCarry.Journal?) {
            this.journal = journal
        }

        override fun keptUpdateJournal() = kept

        override fun saveKeptUpdateJournal(journal: SystemCarry.Journal?) {
            kept = journal
        }
    }

    /** Two coding agents, one of which Locus can't install any more. */
    private object Agents : LinuxAgentRecipes {
        var present = listOf("claude-acp")
        override suspend fun installed() = present
        override fun name(id: String) = mapOf("claude-acp" to "Claude", "broken" to "Broken").getOrDefault(id, null)
        override fun script(id: String) = if (id == "gone") null else "install-agent $id"
    }

    private fun TestScope.setup(linux: FakeLinux, background: LinuxSetup.Background? = null) =
        LinuxSetup(linux, backgroundScope as CoroutineScope, background)

    @Test
    fun `install adds Linux then each package, and ends ready`() = runTest {
        val linux = FakeLinux()
        val setup = setup(linux)
        setup.install(listOf(LinuxPackage.Git, LinuxPackage.Python))
        assertTrue(setup.state.value.running)
        assertEquals(LinuxOperation.Install, setup.state.value.operation)
        runCurrent()

        val s = setup.state.value
        assertFalse(s.running)
        assertEquals(LinuxStatus.Ready, linux.status.value)
        assertEquals(PackageState.Installed, s.packages[LinuxPackage.Python])
        assertEquals(PackageState.Installed, s.packages[LinuxPackage.Git])
        assertEquals(EngineText.Res(R.string.data_linux_installed, "Python, Git"), s.message)
        assertNull(s.error)
        // apk update once, then one apk add per package, in the offered order.
        assertEquals(listOf("apk update", "apk add --no-progress python3 py3-pip", "apk add --no-progress git"), linux.commands.filter { !it.startsWith("apk info") })
    }

    @Test
    fun `packages already there are not installed again`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply { installed += "git" }
        val setup = setup(linux)
        setup.install(listOf(LinuxPackage.Git))
        runCurrent()
        assertEquals(PackageState.Installed, setup.state.value.packages[LinuxPackage.Git])
        assertTrue(linux.commands.none { it.startsWith("apk add") || it == "apk update" })
    }

    @Test
    fun `a failed download is an error, and Try again installs`() = runTest {
        val linux = FakeLinux().apply { installError = java.io.IOException("Unable to resolve host dl-cdn.alpinelinux.org") }
        val setup = setup(linux)
        setup.install(emptyList())
        runCurrent()
        assertFalse(setup.state.value.running)
        assertEquals(EngineText.Plain("Unable to resolve host dl-cdn.alpinelinux.org"), setup.state.value.error)
        assertTrue(linux.status.value is LinuxStatus.Failed)

        linux.installError = null
        setup.install(emptyList())
        runCurrent()
        assertNull(setup.state.value.error)
        assertEquals(EngineText.Res(R.string.data_linux_ready), setup.state.value.message)
        assertEquals(LinuxStatus.Ready, linux.status.value)
    }

    @Test
    fun `apk update failing marks every package failed`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply { updateFails = true }
        val setup = setup(linux)
        setup.install(listOf(LinuxPackage.Curl, LinuxPackage.Git))
        runCurrent()
        val s = setup.state.value
        assertTrue(s.packages[LinuxPackage.Curl] is PackageState.Failed)
        assertTrue(s.packages[LinuxPackage.Git] is PackageState.Failed)
        val why = EngineText.Res(R.string.data_linux_update_unreachable)
        assertEquals(PackageState.Failed(why), s.packages[LinuxPackage.Curl])
        assertEquals(EngineText.Res(R.string.data_linux_with_output, EngineText.Res(R.string.data_linux_update_failed, why), "fetch failed"), s.error)
    }

    @Test
    fun `one package failing doesn't stop the others`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply { failingApk = "nodejs" }
        val setup = setup(linux)
        setup.install(listOf(LinuxPackage.Node, LinuxPackage.Curl))
        runCurrent()
        val s = setup.state.value
        val failed = assertNotNull(s.packages[LinuxPackage.Node] as? PackageState.Failed)
        assertEquals(
            EngineText.Res(R.string.data_linux_with_output, EngineText.Res(R.string.data_linux_package_exit, "1"), "ERROR: unable to select packages"),
            failed.detail,
        )
        assertEquals(PackageState.Installed, s.packages[LinuxPackage.Curl])
        assertEquals(EngineText.Plural(R.plurals.data_linux_packages_failed, 1, 1, 2), s.error)
    }

    @Test
    fun `cancel stops an install and nothing is left waiting`() = runTest {
        val linux = FakeLinux().apply { gate = CompletableDeferred() }
        val setup = setup(linux)
        setup.install(listOf(LinuxPackage.Python))
        runCurrent()
        assertTrue(setup.state.value.cancellable)
        assertEquals(PackageState.Queued, setup.state.value.packages[LinuxPackage.Python])

        setup.cancel()
        runCurrent()
        val s = setup.state.value
        assertFalse(s.running)
        assertTrue(s.cancelled)
        assertEquals(PackageState.Unknown, s.packages[LinuxPackage.Python])
        assertNull(s.error)
        // A new install can start after a cancel.
        linux.gate = null
        setup.install(emptyList())
        runCurrent()
        assertEquals(LinuxStatus.Ready, linux.status.value)
    }

    @Test
    fun `install hands the request to the background job, which runs it`() = runTest {
        val started = mutableListOf<LinuxSetupRequest>()
        var cancelled = 0
        val linux = FakeLinux()
        val setup = setup(linux, object : LinuxSetup.Background {
            override fun start(request: LinuxSetupRequest, onRejected: (Throwable) -> Unit) { started += request }
            override fun cancel() { cancelled++ }
        })
        setup.install(setOf(LinuxPackage.Curl, LinuxPackage.Python))
        // Shown as running at once, before the job starts; a second tap does nothing.
        assertTrue(setup.state.value.running)
        setup.install(setOf(LinuxPackage.Git))
        // Each request names its run (an id), so only the packages and the flag are compared.
        assertEquals(listOf(LinuxPackage.Python, LinuxPackage.Curl), started.single().packages)
        assertFalse(started.single().reinstall)

        // The job calls execute, in the same process: the state the screens read follows it.
        setup.execute(started.single())
        assertFalse(setup.state.value.running)
        assertEquals(PackageState.Installed, setup.state.value.packages[LinuxPackage.Curl])

        // Cancelling a job that never started still resets the card.
        setup.install(emptyList(), reinstall = true)
        setup.cancel()
        assertEquals(1, cancelled)
        assertFalse(setup.state.value.running)
        assertTrue(setup.state.value.cancelled)
    }

    // Before, Reinstall removed Linux (the home folder with it) and put back only the offered tools; now it keeps the
    // home folder and puts back every package the user added (docs/design/linux-setup.md, "Updates keep your home").
    @Test
    fun `reinstall keeps the home folder and installs every package the user added again`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply { installed += listOf("git", "htop"); world = listOf("htop", "ripgrep") }
        val setup = setup(linux)
        setup.install(listOf(LinuxPackage.Git), reinstall = true)
        assertEquals(LinuxOperation.Reinstall, setup.state.value.operation)
        runCurrent()
        assertEquals(LinuxStatus.Ready, linux.status.value)
        assertEquals(1, linux.replaced)
        // The world diff, then the offered tools that were installed (in case world couldn't be read): one apk add.
        assertEquals(setOf("htop", "ripgrep", "git"), linux.installed)
        assertTrue("apk add --no-progress 'htop' 'ripgrep' 'git'" in linux.commands)
        assertEquals(EngineText.Res(R.string.data_linux_reinstalled_kept), setup.state.value.message)
        val report = assertNotNull(setup.state.value.update)
        assertTrue(report.finished)
        assertFalse(report.isUpdate)
        assertEquals(listOf("htop", "ripgrep", "git"), report.reinstalled)
        assertEquals("/root/locus-backup/${linux.journal!!.stamp}", report.backup)
        assertEquals(PackageState.Installed, setup.state.value.packages[LinuxPackage.Git])
    }

    @Test
    fun `an update puts back packages and agents, and says which didn't come back and why`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply { updateAvailable = true; world = listOf("git", "oldpkg", "htop"); missing += "oldpkg" }
        Agents.present = listOf("claude-acp", "broken", "gone")
        val setup = LinuxSetup(linux, backgroundScope as CoroutineScope, null, Agents)
        val preview = setup.previewUpdate()
        assertEquals(LinuxUpdatePreview("3.24.3", "3.25.0", listOf("git", "oldpkg", "htop"), listOf("Claude", "Broken", "gone"), listOf("etc", "usr/local")), preview)

        setup.install(emptyList(), reinstall = true)
        assertEquals(LinuxOperation.Update, setup.state.value.operation)
        runCurrent()
        val report = assertNotNull(setup.state.value.update)
        assertTrue(report.isUpdate)
        assertTrue(report.finished)
        // All at once failed, so one by one: only the renamed one is missing.
        assertEquals(setOf("git", "htop"), linux.installed)
        assertEquals(listOf("git", "htop", "Claude"), report.reinstalled)
        assertEquals(
            listOf(
                ReinstallFailure("oldpkg", ReinstallProblem.Missing),
                ReinstallFailure("Broken", ReinstallProblem.Failed, "done"),
                ReinstallFailure("gone", ReinstallProblem.UnknownAgent),
            ),
            report.failed,
        )
        assertEquals(EngineText.Res(R.string.data_linux_updated, "3.25.0"), setup.state.value.message)

        // Read once, the summary goes; the journal with it.
        setup.dismissUpdate()
        runCurrent()
        assertNull(setup.state.value.update)
        assertNull(linux.journal)
        Agents.present = listOf("claude-acp")
    }

    @Test
    fun `offline after the swap keeps what's left for Finish, which puts it back later`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply { world = listOf("git"); updateFails = true }
        val setup = setup(linux)
        setup.install(emptyList(), reinstall = true)
        runCurrent()
        val waiting = assertNotNull(setup.state.value.update)
        assertFalse(waiting.finished)
        assertEquals(listOf("git"), waiting.pending)
        assertEquals(EngineText.Res(R.string.data_linux_update_unfinished, EngineText.Res(R.string.data_linux_update_unreachable)), setup.state.value.error)
        assertEquals(SystemCarry.Step.REINSTALLING, linux.journal?.step)
        // Not dismissable while packages wait.
        setup.dismissUpdate()
        assertNotNull(setup.state.value.update)

        // A restart shows it again, from the journal.
        val restarted = setup(linux)
        runCurrent()
        assertEquals(listOf("git"), restarted.state.value.update?.pending)

        linux.updateFails = false
        restarted.finishUpdate()
        runCurrent()
        assertEquals(1, linux.replaced, "Finish doesn't download a new system again")
        assertTrue(restarted.state.value.update!!.finished)
        assertEquals(setOf("git"), linux.installed)
    }

    @Test
    fun `a new reinstall while packages still wait carries them over`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply { world = listOf("git", "htop"); updateFails = true }
        val setup = setup(linux)
        setup.install(emptyList(), reinstall = true)
        runCurrent()
        assertEquals(listOf("git", "htop"), setup.state.value.update?.pending)

        // The new system's world doesn't list them; the waiting journal does.
        linux.world = emptyList()
        linux.updateFails = false
        assertEquals(listOf("git", "htop"), setup.previewUpdate().packages)
        setup.install(emptyList(), reinstall = true)
        runCurrent()
        assertEquals(2, linux.replaced)
        assertEquals(setOf("git", "htop"), linux.installed)
        assertTrue(setup.state.value.update!!.finished)
    }

    @Test
    fun `a failed download leaves the old system and no journal`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply { installed += "git"; world = listOf("git"); replaceError = java.io.IOException("Unable to resolve host") }
        val setup = setup(linux)
        setup.install(emptyList(), reinstall = true)
        runCurrent()
        assertEquals(EngineText.Plain("Unable to resolve host"), setup.state.value.error)
        assertEquals(setOf("git"), linux.installed)
        assertNull(setup.state.value.update)
        assertEquals(LinuxStatus.Ready, linux.status.value)
    }

    @Test
    fun `cancelling while packages go back keeps the new system and says Finish will do the rest`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply { world = listOf("git", "htop"); apkGate = CompletableDeferred() }
        val setup = setup(linux)
        setup.install(emptyList(), reinstall = true)
        runCurrent()
        assertTrue(setup.state.value.running)
        setup.cancel()
        runCurrent()
        assertFalse(setup.state.value.running)
        assertEquals(EngineText.Res(R.string.data_linux_update_paused), setup.state.value.message)
        assertEquals(listOf("git", "htop"), setup.state.value.update?.pending)
    }

    @Test
    fun `Reinstall from the packages screen puts missing packages back with one apk update and one apk add`() = runTest {
        // Both are in world, but an apk add that stopped left nothing installed.
        val linux = FakeLinux(LinuxStatus.Ready).apply { world = listOf("git", "htop") }
        val setup = setup(linux)
        assertEquals(listOf(MissingPackage("git"), MissingPackage("htop")), setup.missingPackages(installed = emptySet()))

        setup.reinstallPackages(listOf("git", "htop"))
        assertTrue(setup.state.value.reinstall!!.busy("git"), "the rows show busy at once")
        runCurrent()
        assertEquals(setOf("git", "htop"), linux.installed)
        assertEquals(1, linux.commands.count { it == "apk update" })
        assertEquals(listOf("apk add --no-progress 'git' 'htop'"), linux.commands.filter { it.startsWith("apk add") })
        assertEquals(PackageReinstallRun(listOf("git", "htop"), running = false, done = setOf("git", "htop")), setup.state.value.reinstall)
        assertEquals(EngineText.Res(R.string.data_linux_installed, "git, htop"), setup.state.value.message)
        assertNull(setup.state.value.error)
        assertFalse(setup.state.value.running)
        assertEquals(emptyList(), setup.missingPackages(installed = linux.installed))
        assertNull(linux.journal, "no update, so no journal is made")
    }

    @Test
    fun `a partial failure says which and why, goes into the update's journal, and Try again retries only those`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply {
            installed += "git"
            missing += "oldpkg"
            journal = SystemCarry.Journal("s", "3.24.3", "3.25.0", SystemCarry.Step.REINSTALLING, packages = listOf("git", "ripgrep", "oldpkg"), done = listOf("git"))
        }
        val setup = setup(linux)
        runCurrent()
        assertEquals(listOf("ripgrep", "oldpkg"), setup.missingPackages(setOf("git")).map { it.name })

        setup.reinstallPackages(listOf("ripgrep", "oldpkg"))
        runCurrent()
        // All at once failed, so one by one: only the renamed one didn't come back.
        assertEquals(setOf("git", "ripgrep"), linux.installed)
        val run = setup.state.value.reinstall!!
        assertEquals(setOf("ripgrep"), run.done)
        assertEquals(mapOf("oldpkg" to LinuxUpdateReport.REASON_MISSING), run.failed)
        // The Packages screen's rows explain it: a note on the card, not an error banner.
        assertNull(setup.state.value.error)
        assertEquals(EngineText.Plural(R.plurals.data_linux_packages_again_failed, 1, 1, 2), setup.state.value.message)
        assertEquals(LinuxOperation.Packages, setup.state.value.operation)
        assertEquals(listOf(MissingPackage("oldpkg", ReinstallFailure("oldpkg", ReinstallProblem.Missing))), setup.missingPackages(linux.installed))

        // The card's summary agrees: every package was tried, so the update is done, with oldpkg failed.
        val journal = linux.journal!!
        assertEquals(SystemCarry.Step.DONE, journal.step)
        assertEquals(listOf("git", "ripgrep"), journal.done)
        val report = setup.state.value.update!!
        assertTrue(report.finished)
        assertEquals(listOf("oldpkg"), report.failedPackages)
        assertEquals(listOf(ReinstallFailure("oldpkg", ReinstallProblem.Missing)), report.failed)

        // Try again, once the release has it.
        linux.missing.clear()
        linux.commands.clear()
        setup.reinstallPackages(report.failedPackages)
        runCurrent()
        assertEquals(listOf("apk add --no-progress 'oldpkg'"), linux.commands.filter { it.startsWith("apk add") })
        assertEquals(emptyList(), setup.state.value.update!!.failed)
        assertEquals(emptyList(), setup.missingPackages(linux.installed))
    }

    @Test
    fun `offline, Reinstall keeps the missing packages and says why, and a retry installs them`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply { world = listOf("htop"); updateFails = true }
        val setup = setup(linux)
        setup.reinstallPackages(listOf("htop"))
        runCurrent()
        val run = setup.state.value.reinstall!!
        assertFalse(run.running)
        assertEquals(EngineText.Res(R.string.data_linux_update_unreachable), run.error)
        assertEquals(EngineText.Res(R.string.data_linux_update_failed, EngineText.Res(R.string.data_linux_update_unreachable)), setup.state.value.error)
        assertTrue(linux.commands.none { it.startsWith("apk add") }, "nothing is tried without the index")
        assertEquals(listOf(MissingPackage("htop")), setup.missingPackages(linux.installed))

        linux.updateFails = false
        setup.reinstallPackages(listOf("htop"))
        runCurrent()
        assertEquals(setOf("htop"), linux.installed)
        assertNull(setup.state.value.reinstall!!.error)
    }

    @Test
    fun `Reinstall ignores names apk couldn't have written, and does nothing while something else runs`() = runTest {
        val linux = FakeLinux().apply { gate = CompletableDeferred() }
        val setup = setup(linux)
        setup.reinstallPackages(listOf("; rm -rf /", ""))
        runCurrent()
        assertNull(setup.state.value.reinstall)
        assertTrue(linux.commands.isEmpty())

        setup.install(emptyList())
        runCurrent()
        assertTrue(setup.state.value.running)
        setup.reinstallPackages(listOf("htop"))
        assertNull(setup.state.value.reinstall)
        linux.gate!!.complete(Unit)
        runCurrent()
        assertTrue(linux.commands.none { it.startsWith("apk add") })
    }

    @Test
    fun `a package reinstall is its own operation, cancellable, and a cancel keeps what's installed`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply { installed += "git"; apkGate = CompletableDeferred() }
        val setup = setup(linux)
        setup.reinstallPackages(listOf("htop", "ripgrep"))
        assertEquals(LinuxOperation.Packages, setup.state.value.operation)
        runCurrent()
        assertTrue(setup.state.value.cancellable)
        setup.cancel()
        runCurrent()
        assertFalse(setup.state.value.running)
        assertEquals(EngineText.Res(R.string.data_linux_packages_cancelled), setup.state.value.message)
        assertFalse(setup.state.value.reinstall!!.running)
        assertEquals(setOf("git"), linux.installed, "nothing is removed")
    }

    @Test
    fun `apk's database locked by another command is never recorded as the package failing`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply {
            locked += "htop"
            journal = SystemCarry.Journal("s", "3.24.3", "3.25.0", SystemCarry.Step.REINSTALLING, packages = listOf("htop", "git"))
        }
        val setup = setup(linux)
        runCurrent()
        setup.reinstallPackages(listOf("htop", "git"))
        runCurrent()
        assertEquals(mapOf("htop" to LinuxUpdateReport.REASON_LOCKED), setup.state.value.reinstall!!.failed)
        val journal = linux.journal!!
        assertFalse("htop" in journal.failed, "a lock isn't the package's fault")
        assertEquals(listOf("htop"), journal.pendingPackages)
        assertEquals(SystemCarry.Step.REINSTALLING, journal.step, "htop is still to install")
        assertEquals(listOf(MissingPackage("htop", ReinstallFailure("htop", ReinstallProblem.Locked))), setup.missingPackages(linux.installed))
    }

    @Test
    fun `dismissing the summary keeps what it couldn't put back for the Missing list, and a retry updates that record`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply {
            installed += "git"
            missing += "oldpkg"
            journal = SystemCarry.Journal("s", "3.24.3", "3.25.0", SystemCarry.Step.DONE, packages = listOf("git", "oldpkg"), done = listOf("git"), failed = mapOf("oldpkg" to "missing"))
        }
        val setup = setup(linux)
        runCurrent()
        setup.dismissUpdate()
        // Before the delete has run, a reinstall is asked for: the delete goes first, under the same lock.
        linux.missing.clear()
        setup.reinstallPackages(listOf("oldpkg"))
        runCurrent()
        assertNull(linux.journal)
        assertNull(setup.state.value.update, "the banner stays dismissed")
        assertEquals(listOf("git", "oldpkg"), linux.kept!!.done, "the retry's result went into the kept record")
        assertEquals(emptyList(), setup.missingPackages(linux.installed))

        // Dismissed with a failure still there: it stays missing, with its reason, after a restart too.
        linux.installed -= "oldpkg"
        linux.kept = linux.kept!!.copy(done = listOf("git"), failed = mapOf("oldpkg" to "missing"))
        assertEquals(listOf(MissingPackage("oldpkg", ReinstallFailure("oldpkg", ReinstallProblem.Missing))), setup(linux).missingPackages(linux.installed))

        // A new reinstall replaces the record, as it did the journal.
        setup.install(emptyList(), reinstall = true)
        runCurrent()
        assertNull(linux.kept)
    }

    @Test
    fun `the last package reinstall's outcome is cleared when anything else runs`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply { world = listOf("htop"); updateFails = true }
        val setup = setup(linux)
        setup.reinstallPackages(listOf("htop"))
        runCurrent()
        assertNotNull(setup.state.value.reinstall?.error)
        setup.repair()
        assertNull(setup.state.value.reinstall)
        runCurrent()

        setup.reinstallPackages(listOf("htop"))
        runCurrent()
        assertNotNull(setup.state.value.reinstall?.error)
        linux.updateFails = false
        setup.install(emptyList(), reinstall = true)
        runCurrent()
        assertTrue(setup.state.value.update!!.finished)
        assertNull(setup.state.value.reinstall, "a reinstall from the card that worked leaves no stale offline banner")
    }

    @Test
    fun `reading what's missing passes a cancel on`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply { planError = kotlinx.coroutines.CancellationException("screen left") }
        val setup = setup(linux)
        kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> { setup.missingPackages(emptySet()) }
        linux.planError = java.io.IOException("unreadable")
        assertEquals(emptyList(), setup.missingPackages(emptySet()), "other failures read as nothing missing")
    }

    @Test
    fun `repair reports the release, or why it couldn't`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready)
        val setup = setup(linux)
        setup.repair()
        assertEquals(LinuxOperation.Repair, setup.state.value.operation)
        assertFalse(setup.state.value.cancellable)
        runCurrent()
        assertEquals(EngineText.Res(R.string.data_linux_repaired, "3.24.3"), setup.state.value.message)

        linux.repairError = IllegalStateException("Linux's own files are damaged or missing. Reinstall it to fix this.")
        setup.repair()
        runCurrent()
        assertEquals(EngineText.Plain("Linux's own files are damaged or missing. Reinstall it to fix this."), setup.state.value.error)
        assertFalse(setup.state.value.running)
    }

    @Test
    fun `remove uninstalls and forgets the packages`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply { installed += "git" }
        val setup = setup(linux)
        setup.refreshPackages()
        runCurrent()
        assertEquals(setOf(LinuxPackage.Git), setup.state.value.installedPackages)

        setup.remove()
        runCurrent()
        assertEquals(LinuxStatus.NotInstalled, linux.status.value)
        assertTrue(setup.state.value.packages.isEmpty())
        assertEquals(EngineText.Res(R.string.data_linux_removed), setup.state.value.message)
        setup.outcomeShown()
        assertNull(setup.state.value.message)
    }

    /** A background whose hand-off [fails] (thrown at once) or that keeps [onRejected] for a later failure. */
    private class Handoff(val fails: Boolean = false) : LinuxSetup.Background {
        var onRejected: ((Throwable) -> Unit)? = null
        val started = mutableListOf<LinuxSetupRequest>()
        override fun start(request: LinuxSetupRequest, onRejected: (Throwable) -> Unit) {
            if (fails) throw IllegalStateException("WorkManager is not initialized properly")
            started += request
            this.onRejected = onRejected
        }
        override fun cancel() = Unit
    }

    @Test
    fun `a job WorkManager refuses at once doesn't leave the card installing, and a retry starts`() = runTest {
        val setup = setup(FakeLinux(), Handoff(fails = true))
        setup.install(listOf(LinuxPackage.Git))
        val s = setup.state.value
        assertFalse(s.running)
        assertEquals(EngineText.Res(R.string.data_linux_not_started, "WorkManager is not initialized properly"), s.error)
        assertEquals(PackageState.Unknown, s.packages[LinuxPackage.Git] ?: PackageState.Unknown)

        val working = Handoff()
        val retry = setup(FakeLinux(), working)
        retry.install(emptyList())
        assertTrue(retry.state.value.running)
        assertEquals(1, working.started.size)
    }

    @Test
    fun `an enqueue that fails later resets the card`() = runTest {
        val handoff = Handoff()
        val setup = setup(FakeLinux(), handoff)
        setup.install(emptyList())
        assertTrue(setup.state.value.running)
        handoff.onRejected!!(java.io.IOException("disk full"))
        assertFalse(setup.state.value.running)
        assertEquals(EngineText.Res(R.string.data_linux_not_started, "disk full"), setup.state.value.error)
        setup.install(emptyList())
        assertTrue(setup.state.value.running, "a new try starts")
    }

    @Test
    fun `a job that ends before it ran resets the card, one that ran is left alone`() = runTest {
        val handoff = Handoff()
        val setup = setup(FakeLinux(), handoff)
        setup.install(emptyList())
        setup.jobEnded(handoff.started.last().run, stopped = true) // cancelled from the notification while it waited
        assertFalse(setup.state.value.running)
        assertTrue(setup.state.value.cancelled)

        setup.install(emptyList())
        setup.execute(handoff.started.last())
        val done = setup.state.value
        setup.jobEnded(handoff.started.last().run, stopped = false)
        assertEquals(done, setup.state.value)
        assertFalse(done.cancelled)
    }

    @Test
    fun `an inline run cancelled before it starts recovers, and a user cancel stays a cancel`() = runTest {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        val setup = LinuxSetup(FakeLinux(), scope, null)
        setup.install(emptyList())
        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        runCurrent()
        assertFalse(setup.state.value.running)
        assertNotNull(setup.state.value.error)

        val scope2 = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        val again = LinuxSetup(FakeLinux(), scope2, null)
        again.install(emptyList())
        again.cancel()
        runCurrent()
        assertFalse(again.state.value.running)
        assertTrue(again.state.value.cancelled)
        assertNull(again.state.value.error)

        again.repair()
        scope2.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        runCurrent()
        assertFalse(again.state.value.running, "a quick operation whose coroutine never ran recovers too")
    }

    @Test
    fun `an earlier job ending can't reset a newer run`() = runTest {
        val handoff = Handoff()
        val setup = setup(FakeLinux(), handoff)
        setup.install(emptyList())
        val old = handoff.started.last().run
        setup.cancel() // the user cancels the first install before its job ran
        setup.install(listOf(LinuxPackage.Git)) // and starts another
        val newer = handoff.started.last().run
        assertTrue(old != newer)

        // The first job's worker now finishes (its finally block) and reports a stop.
        setup.jobEnded(old, stopped = true)
        assertTrue(setup.state.value.running, "the new run is still shown")
        assertFalse(setup.state.value.cancelled)
        handoff.onRejected!!.invoke(IllegalStateException("late")) // the newer run's own rejection still counts
        assertFalse(setup.state.value.running)
    }
}
