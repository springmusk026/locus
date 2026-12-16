package dev.locus.core.data.linux

import dev.locus.core.data.R
import dev.locus.core.linux.CommandResult
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.LinuxStatus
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
                    val names = command.removePrefix("apk add --no-progress ").split(" ")
                    if (failingApk in names) CommandResult(1, "ERROR: unable to select packages", timedOut = false, truncated = false)
                    else CommandResult(0, "OK", timedOut = false, truncated = false).also { installed += names }
                }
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

    @Test
    fun `reinstall removes Linux first and installs the packages again`() = runTest {
        val linux = FakeLinux(LinuxStatus.Ready).apply { installed += listOf("git", "curl") }
        val setup = setup(linux)
        setup.install(listOf(LinuxPackage.Git), reinstall = true)
        assertEquals(LinuxOperation.Reinstall, setup.state.value.operation)
        runCurrent()
        assertEquals(LinuxStatus.Ready, linux.status.value)
        assertEquals(setOf("git"), linux.installed)
        assertEquals(EngineText.Res(R.string.data_linux_reinstalled_with, "Git"), setup.state.value.message)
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
