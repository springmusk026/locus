package dev.locus.core.data.acp

import dev.locus.core.data.remote.BriskSleep
import dev.locus.core.data.remote.TestSshServer
import dev.locus.core.model.SshAuth
import dev.locus.core.model.SshHost
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Agents on an SSH machine (docs/design/external-agents.md, "Where an agent runs"), with the real SshService against
 * [TestSshServer]: the state, setting up, signing in and the folder browser. Real time: the server and programs are real.
 */
class MachineAgentsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val graph = TestGraph(scope)
    private val dir = Files.createTempDirectory("machine-agents").toFile()
    private val home = File(dir, "home/${TestSshServer.USER}").apply { mkdirs() }.canonicalFile
    private var server: TestSshServer? = null
    private val external = graph.externalAgents
    private val machines = external.machines
    private val ran = File(home, "ran")

    /** Its program is `locus-fake-agent`; its install puts that in ~/.local/bin, as the vendors' own installers do. */
    private fun fake(install: String = INSTALL, check: String? = "touch ~/ran; test -s ~/.fake/auth", login: AgentLogin? = null, optional: Boolean = false) = ExternalAgentSpec(
        id = "fake", name = "Fake", command = "locus-fake-agent", binary = "locus-fake-agent", phoneInstall = null, signIn = null,
        desktopInstall = install, desktopSignIn = null, login = login, credentialCheck = check, signInOptional = optional, source = "",
    )

    private fun use(spec: ExternalAgentSpec) = spec.also { machines.find = { _, _ -> it } }

    @After
    fun tearDown() {
        server?.let { runCatching { it.close() } }
        scope.cancel()
        dev.locus.core.model.FileTrees.delete(dir)
    }

    private suspend fun trusted(fingerprint: String? = null, keepInput: Boolean = true) {
        val s = TestSshServer(home, File(dir, "keys").apply { mkdirs() }, halfOpen = keepInput).also { server = it }
        graph.settingsRepository.saveSshHost(
            SshHost("h1", "build", "127.0.0.1", s.port, TestSshServer.USER, SshAuth.PASSWORD.id, fingerprint ?: graph.ssh.probeFingerprint("127.0.0.1", s.port)),
            password = TestSshServer.PASSWORD, privateKey = null, passphrase = null,
        )
    }

    private suspend fun checked(): MachineAgentState {
        machines.check("fake", "h1", force = true)
        return withTimeout(LIMIT) { machines.states.first { all -> all[KEY]?.let { !it.checking && it.status != null } == true }.getValue(KEY) }
    }

    private suspend fun installed(): AgentInstall = withTimeout(LIMIT) { machines.install.first { it?.result != null }!! }

    private fun put(name: String, text: String) = File(home, name).apply { parentFile.mkdirs(); writeText(text); setExecutable(true) }

    @Test
    fun `the state goes from not installed to needs sign-in to ready, found where the installers put it`() = runBlocking {
        trusted()
        use(fake())
        assertEquals(MachineAgentState.Status.NOT_INSTALLED, checked().status)
        put(".local/bin/locus-fake-agent", "#!/bin/sh\n")
        machines.check("fake", "h1", force = true)
        withTimeout(LIMIT) { machines.states.first { it[KEY]?.status == MachineAgentState.Status.NEEDS_SIGN_IN } }
        put(".fake/auth", "x")
        machines.check("fake", "h1", force = true)
        withTimeout(LIMIT) { machines.states.first { it[KEY]?.status == MachineAgentState.Status.READY } }
        Unit
    }

    @Test
    fun `the check hears the version where one matters, and a program that says none or hangs leaves it unknown`() = runBlocking {
        trusted()
        // For the one that hangs: the login shell sets a PATH of its own, so the short pause goes in the user's own file.
        put(".profile", "PATH=\"${BriskSleep.before(File(dir, "brisk"))}\$PATH\"\n")
        val oldest = OldestVersion("2.0.0", java.time.LocalDate.of(2027, 2, 16), OldestVersion.Why.AUTO_MODE, "")
        put(".fake/auth", "x")
        put(".local/bin/locus-fake-agent", "#!/bin/sh\n[ \"\$1\" = --version ] && echo 1.9.3\n")
        use(fake().copy(oldest = oldest))
        checked().let {
            assertEquals(MachineAgentState.Status.READY, it.status)
            assertEquals("1.9.3", it.version)
        }
        put(".local/bin/locus-fake-agent", "#!/bin/sh\necho 'unknown option' >&2; exit 2\n")
        machines.check("fake", "h1", force = true)
        withTimeout(LIMIT) { machines.states.first { it[KEY]?.let { s -> !s.checking && s.version == null } == true } }
        // Stopped by itself, and the sign-in it found before stands.
        put(".local/bin/locus-fake-agent", "#!/bin/sh\nexec sleep 300\n")
        machines.check("fake", "h1", force = true)?.join()
        assertEquals(MachineAgentState.Status.READY to null, machines.states.value[KEY]?.let { it.status to it.version })
    }

    @Test
    fun `a chat's agent tells its version, and a missing one has none`() {
        val spec = fake()
        val ready = ExternalPhase.Ready
        machines.heard(spec.id, "h1", "1.0.0")
        machines.saw(spec, "h1", ready)
        assertEquals("1.0.0", machines.states.value[KEY]?.version)
        machines.heard(spec.id, "h1", "1.1.0")
        assertEquals("1.1.0", machines.states.value[KEY]?.version)
        machines.saw(spec, "h1", ExternalPhase.Offline(ExternalProblem.NotInstalled("")))
        assertNull(machines.states.value[KEY]?.version)
    }

    @Test
    fun `an answer is kept for a while, so looking again doesn't connect`() = runBlocking {
        trusted()
        put(".local/bin/locus-fake-agent", "#!/bin/sh\n")
        use(fake())
        val first = checked()
        server?.close()
        machines.check("fake", "h1")
        delay(300)
        assertEquals(first, machines.states.value[KEY])
    }

    @Test
    fun `a machine that can't be reached and one that refuses are told apart`() = runBlocking {
        trusted()
        use(fake())
        server?.close()
        checked().let {
            assertEquals(MachineAgentState.Status.UNREACHABLE, it.status)
            assertTrue(it.message.isNotBlank())
        }
        trusted(fingerprint = "")
        machines.check("fake", "h1", force = true)
        withTimeout(LIMIT) { machines.states.first { it[KEY]?.status == MachineAgentState.Status.REFUSED } }
        Unit
    }

    @Test
    fun `with ssh_exec denied nothing runs on the machine`() = runBlocking {
        trusted()
        put(".local/bin/locus-fake-agent", "#!/bin/sh\n")
        graph.settingsRepository.setToolPolicy("ssh_exec", ToolPolicy.DENY)
        val spec = use(fake(install = "touch ~/ran", login = AgentLogin("touch ~/ran", "")))
        machines.check("fake", "h1", force = true)
        machines.install("fake", "h1")
        assertEquals(AgentInstall.Result.FAILED, installed().result)
        external.signIns.start(spec, machines.login("h1", null))
        withTimeout(LIMIT) { external.signIns.current.first { it?.phase is AgentSignIn.Phase.Failed } }
        assertNull(machines.states.value[KEY]?.status.takeIf { it != MachineAgentState.Status.REFUSED })
        assertFalse(ran.exists())
    }

    @Test
    fun `an install runs its command, shows its output and finds the agent afterwards`() = runBlocking {
        trusted()
        use(fake())
        machines.install("fake", "h1")
        val done = installed()
        assertEquals(AgentInstall.Result.DONE, done.result, done.log)
        assertEquals("it's \"in\" \\ place\nand done", done.log)
        assertEquals(false, done.signedIn)
        assertEquals(MachineAgentState.Status.NEEDS_SIGN_IN, machines.states.value[KEY]?.status)
    }

    @Test
    fun `a failed install keeps the machine's own error, and one that installs nothing is a failure`() = runBlocking {
        trusted()
        use(fake(install = "echo 'npm error code EACCES' >&2; exit 243"))
        machines.install("fake", "h1")
        installed().let {
            assertEquals(AgentInstall.Result.FAILED, it.result)
            assertEquals(243, it.exitCode)
            assertEquals("npm error code EACCES", it.log)
        }
        // Try again right as the failure shows starts a new one, every time: the last one's job may still be ending.
        repeat(5) { n ->
            machines.install("fake", "h1")
            assertTrue(machines.install.value?.running == true, "try $n")
            installed()
        }
        machines.dismissInstall()
        // As `curl … | bash` ends when the download fails.
        use(fake(install = "echo 'curl: (6) Could not resolve host' >&2 | sh"))
        machines.install("fake", "h1")
        installed().let {
            assertEquals(0, it.exitCode)
            assertEquals(AgentInstall.Result.FAILED, it.result)
        }
    }

    @Test
    fun `Cancel stops the installer and what it started`() = runBlocking {
        trusted()
        use(fake(install = "sh -c 'echo \$\$ > ~/child; exec sleep 300' & echo working; wait"))
        machines.install("fake", "h1")
        val child = File(home, "child")
        withTimeout(LIMIT) { while (!child.exists() || child.readText().isBlank()) delay(50) }
        val pid = child.readText().trim().toLong()
        machines.cancelInstall()
        val end = installed()
        assertEquals(AgentInstall.Result.CANCELLED, end.result)
        assertFalse(end.mayStillRun)
        ended(pid)
    }

    /** Until [go] exists the machine sends nothing the program prints, not even which process it is. Ends with the test's folder. */
    private fun holdOutput() = put(
        ".profile",
        "mkfifo ~/held\n( exec <~/held; while [ ! -f ~/go ]; do [ -d ~ ] || exit; sleep 0.05; done; exec cat ) &\nexec >~/held\n",
    )

    /**
     * Process [pid], which would run for 5 minutes, was stopped. One the stop script ended counts as alive until whoever
     * has it now took its exit code, so this waits for that.
     */
    private suspend fun ended(pid: Long) {
        ProcessHandle.of(pid).orElse(null)?.onExit()?.let { withTimeout(LIMIT) { it.await() } }
    }

    private suspend fun child(): Long {
        val child = File(home, "child")
        withTimeout(LIMIT) { while (!child.exists() || !child.readText().endsWith("\n")) delay(20) }
        return child.readText().trim().toLong()
    }

    @Test
    fun `Cancel before the machine said which process it is still stops the installer`() = runBlocking {
        trusted()
        holdOutput()
        use(fake(install = CHILD))
        machines.install("fake", "h1")
        val pid = child()
        machines.cancelInstall()
        put("go", "")
        val end = installed()
        assertEquals(AgentInstall.Result.CANCELLED, end.result)
        assertFalse(end.mayStillRun)
        ended(pid)
    }

    @Test
    fun `Cancel before the machine confirmed the start still stops the installer`() = runBlocking {
        trusted()
        use(fake(install = CHILD))
        val confirm = CountDownLatch(1)
        server!!.onStarted = { confirm.await() }
        try {
            machines.install("fake", "h1")
            val pid = child()
            machines.cancelInstall()
            confirm.countDown()
            val end = installed()
            assertEquals(AgentInstall.Result.CANCELLED, end.result)
            assertFalse(end.mayStillRun)
            ended(pid)
        } finally {
            confirm.countDown()
        }
    }

    @Test
    fun `Cancel stops a sign-in the machine started but hasn't told about yet`() = runBlocking {
        for (held in listOf(true, false)) {
            server?.close()
            trusted()
            File(home, "child").delete()
            File(home, "go").delete()
            if (held) holdOutput() else File(home, ".profile").delete()
            val confirm = CountDownLatch(if (held) 0 else 1)
            server!!.onStarted = { confirm.await() }
            try {
                external.signIns.start(fake(check = null, login = AgentLogin(CHILD, "")), machines.login("h1", null))
                val pid = child()
                external.signIns.cancel()
                confirm.countDown()
                put("go", "")
                assertFalse(cancelled().mayStillRun)
                ended(pid)
            } finally {
                confirm.countDown()
            }
        }
    }

    private suspend fun cancelled(): AgentSignIn = withTimeout(LIMIT) { external.signIns.current.first { it?.phase == AgentSignIn.Phase.Cancelled }!! }

    @Test
    fun `a cancelled sign-in the machine never told about may still run`() = runBlocking {
        trusted()
        machines.announceMs = 500
        holdOutput()
        external.signIns.start(fake(check = null, login = AgentLogin(CHILD, "")), machines.login("h1", null))
        val pid = child()
        try {
            external.signIns.cancel()
            assertTrue(cancelled().mayStillRun)
        } finally {
            put("go", "")
            ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
        }
    }

    @Test
    fun `a cancelled sign-in the machine doesn't stop may still run, confirmed started or not`() = runBlocking {
        for (confirmed in listOf(true, false)) {
            server?.close()
            trusted()
            File(home, "child").delete()
            val confirm = CountDownLatch(if (confirmed) 0 else 1)
            val login = "sh -c 'echo https://example.com/login; echo \$\$ > ~/child; exec sleep 300'"
            server!!.onStarted = { confirm.await() }
            external.signIns.start(fake(check = null, login = AgentLogin(login, "")), machines.login("h1", null))
            val pid = child()
            try {
                // Its link shows only once Locus has the login to stop.
                if (confirmed) withTimeout(LIMIT) { external.signIns.current.first { it?.phase == AgentSignIn.Phase.Waiting } }
                server!!.refusing = true
                external.signIns.cancel()
                confirm.countDown()
                assertTrue(cancelled().mayStillRun, "confirmed: $confirmed")
                assertTrue(ProcessHandle.of(pid).isPresent)
            } finally {
                confirm.countDown()
                ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
            }
        }
    }

    @Test
    fun `a sign-in on the machine shows its link, takes the pasted code and ends signed in`() = runBlocking {
        trusted()
        put(".local/bin/locus-fake-agent", "#!/bin/sh\n")
        val login = "sh -c 'echo \"Open https://example.com/login?a=1\"; echo \"Paste code here if prompted >\"; read c; mkdir -p ~/.fake; echo \"\$c\" > ~/.fake/auth'"
        val spec = use(fake(login = AgentLogin(login, "", pasteBack = true)))
        external.signIns.start(spec, machines.login("h1", null))
        val waiting = withTimeout(LIMIT) { external.signIns.current.first { it?.phase == AgentSignIn.Phase.Waiting }!! }
        assertEquals("h1", waiting.hostId)
        assertEquals("https://example.com/login?a=1", waiting.prompt.url)
        external.signIns.submit("abc#123")
        withTimeout(LIMIT) { external.signIns.current.first { it?.phase == AgentSignIn.Phase.SignedIn } }
        assertEquals("abc#123", File(home, ".fake/auth").readText().trim())
        // Then the list looks again by itself.
        withTimeout(LIMIT) { machines.states.first { it[KEY]?.status == MachineAgentState.Status.READY } }
        Unit
    }

    @Test
    fun `a sign-in on a machine that can't be reached fails with why`() = runBlocking {
        trusted()
        server?.close()
        external.signIns.start(fake(login = AgentLogin("true", "")), machines.login("h1", null))
        val end = withTimeout(LIMIT) { external.signIns.current.first { it?.phase is AgentSignIn.Phase.Failed }!! }
        assertTrue(assertIs<AgentSignIn.Phase.Failed>(end.phase).message.isNotBlank())
    }

    @Test
    fun `on a Mac Claude's missing file can't tell, elsewhere it means signed out`() {
        val check = AgentCatalog.find("claude-acp", emptyList())!!.machineCheck!!
        fun exit(system: String): Int {
            val bin = File(dir, "bin-$system").apply { mkdirs() }
            File(bin, "uname").apply { writeText("#!/bin/sh\necho $system\n"); setExecutable(true) }
            return ProcessBuilder("/bin/sh", "-c", check).apply { environment().let { it["PATH"] = "${bin.path}:/usr/bin:/bin"; it["HOME"] = home.path; it.remove("CLAUDE_CONFIG_DIR") } }.start().waitFor()
        }
        assertEquals(2, exit("Darwin"))
        assertEquals(1, exit("Linux"))
        put(".claude/.credentials.json", "{}")
        assertEquals(0, exit("Darwin"))
    }

    @Test
    fun `the folder browser lists folders only, hidden ones last, and goes up`() = runBlocking {
        trusted()
        listOf("zeta", "Alpha", ".config").forEach { File(home, it).mkdirs() }
        put("notes.txt", "x")
        Files.createSymbolicLink(File(home, "link").toPath(), File(home, "zeta").toPath())
        Files.createSymbolicLink(File(home, "broken").toPath(), File(home, "gone").toPath())
        MachineFolders(graph.ssh).browse("h1") { list ->
            // This server's SFTP starts in the test's own folder rather than the login's home, as a real one does.
            assertTrue(list(null).home)
            val start = list(home.path)
            assertEquals(MachineFolder(home.path, listOf("Alpha", "link", "zeta", ".config")), start)
            assertEquals(home.parent, start.parent)
            File(home, "zeta/inner").mkdirs()
            assertEquals(listOf("inner"), list(start.child("link")).folders)
            assertFalse(list(start.parent).home)
            assertTrue(runCatching { list(start.child("nowhere")) }.exceptionOrNull() is dev.locus.core.agent.ToolException)
        }
    }

    private companion object {
        val KEY = MachineAgent("fake", "h1")
        const val LIMIT = 30_000L

        /** Notes the pid of what it started, then waits for it. */
        const val CHILD = "sh -c 'echo \$\$ > ~/child; exec sleep 300' & wait"
        const val INSTALL = "mkdir -p ~/.local/bin && printf '#!/bin/sh\\n' > ~/.local/bin/locus-fake-agent && chmod 755 ~/.local/bin/locus-fake-agent && " +
            "echo 'it'\\''s \"in\" \\ place' && echo 'and done' >&2"
    }
}
