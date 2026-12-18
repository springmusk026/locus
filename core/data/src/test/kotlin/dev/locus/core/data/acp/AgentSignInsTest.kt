package dev.locus.core.data.acp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Signing an agent in with its own login command, hidden: device code, pasted code, a file appearing, failure, Cancel. */
class AgentSignInsTest {
    /** A login program the test plays: it prints, reads what Locus types, and exits when told. */
    private class FakeLogin : LoginProcess {
        /** Chunks printed; an empty array is the end of the output. */
        private val chunks = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        override val output = object : java.io.InputStream() {
            private var current = ByteArray(0)
            private var at = 0
            private var ended = false
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
            }
            override fun close() {
                closed = true
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reading = true
                if (!ended && at >= current.size) {
                    current = chunks.take()
                    at = 0
                    ended = current.isEmpty()
                }
                if (ended) return -1
                val n = minOf(len, current.size - at)
                System.arraycopy(current, at, b, off, n)
                at += n
                return n
            }
        }
        val typed = StringBuilder()
        @Volatile var code: Int? = null
        @Volatile var stopped = false

        /** Locus's reader has started reading the output. */
        @Volatile var reading = false

        /** Its output was closed by Locus. Closing doesn't end a read here: the worst case, a read close can't interrupt. */
        @Volatile var closed = false

        /** A helper the login started keeps the output open after the login is stopped: it never ends by itself. */
        @Volatile var outputOutlivesStop = false

        /** Ends the output (the test's cleanup). */
        fun end() {
            chunks.put(ByteArray(0))
        }

        fun print(s: String) {
            chunks.put(s.toByteArray())
        }

        fun exit(c: Int) {
            code = c
            chunks.put(ByteArray(0))
        }

        override fun write(text: String) {
            synchronized(typed) { typed.append(text) }
        }
        override fun exitCode(): Int? = code

        /** When set, stopping waits for it, as stopping a login in Linux can take seconds. */
        @Volatile var stopGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

        override suspend fun stop() {
            stopped = true
            stopGate?.await()
            if (!outputOutlivesStop) chunks.put(ByteArray(0))
        }
    }

    private class Launcher(var credential: Boolean = false) : LoginLauncher {
        val started = mutableListOf<Pair<String, Map<String, String>>>()
        val ran = mutableListOf<String>()
        val logins = mutableListOf<FakeLogin>()
        override suspend fun start(command: String, env: Map<String, String>): LoginProcess {
            started += command to env
            return FakeLogin().also { logins += it }
        }
        override suspend fun run(command: String, timeoutMs: Long): Int? {
            ran += command
            return if (credential) 0 else 1
        }
    }

    private val codex = AgentCatalog.builtIn.first { it.id == "codex-acp" }
    private val gemini = AgentCatalog.legacy.first { it.id == "gemini" }
    private val kiro = AgentCatalog.builtIn.first { it.id == "kiro" }

    /** Real time: the login's output arrives on its own thread, as it does from Linux. */
    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            withTimeout(10_000) { scope.block() }
        } finally {
            scope.cancel()
        }
    }

    private fun CoroutineScope.signIns(launcher: Launcher, busy: MutableList<Pair<String, Boolean>> = java.util.Collections.synchronizedList(mutableListOf())) =
        AgentSignIns(launcher, { k, on -> busy += k to on }, this, pollMs = 20, exitGraceMs = 200)

    private suspend fun AgentSignIns.until(test: (AgentSignIn) -> Boolean): AgentSignIn = current.first { it != null && test(it) }!!

    private suspend fun waitFor(test: () -> Boolean) {
        while (!test()) delay(10)
    }

    @Test
    fun `a device code is shown, and the command exiting 0 with the file there is signed in`() = test {
        val launcher = Launcher()
        val busy = mutableListOf<Pair<String, Boolean>>()
        val s = signIns(launcher, busy)
        s.start(codex)
        waitFor { launcher.logins.isNotEmpty() }
        val login = launcher.logins.single()
        // The Codex binary codex-acp bundles, found first ([AgentCatalog.CODEX]): through `codex-acp cli` it printed nothing on the phone.
        assertEquals("${AgentCatalog.CODEX}\nexec \"\$@\" login --device-auth", launcher.started.single().first)
        login.print("1. Open this link in your browser and sign in to your account\n   https://auth.openai.com/codex/device\n\n2. Enter this one-time code\n   ABCD-EFGH\n")
        val waiting = s.until { it.phase == AgentSignIn.Phase.Waiting && it.prompt.code != null }
        assertEquals("https://auth.openai.com/codex/device", waiting.prompt.url)
        assertEquals("ABCD-EFGH", waiting.prompt.code)
        launcher.credential = true
        login.print("Successfully logged in\n")
        login.exit(0)
        s.until { it.phase == AgentSignIn.Phase.SignedIn }
        // The foreground service held Locus while the user was in the browser, and lets go after.
        waitFor { busy.size == 2 }
        assertEquals(listOf("sign-in:codex-acp" to true, "sign-in:codex-acp" to false), busy.toList())
    }

    @Test
    fun `a pasted code is typed into the command, and an error after it says it was refused`() = test {
        val launcher = Launcher()
        val s = signIns(launcher)
        s.start(gemini)
        waitFor { launcher.logins.isNotEmpty() }
        val login = launcher.logins.single()
        assertEquals(mapOf("NO_BROWSER" to "true"), launcher.started.single().second)
        assertTrue("script -qfec" in launcher.started.single().first)
        login.print("Please visit the following URL to authorize the application:\n\nhttps://accounts.google.com/o/oauth2/v2/auth?x=1\n\nEnter the authorization code: ")
        s.until { it.prompt.flow == LoginPrompt.Flow.PASTE_CODE }
        s.submit("  4/0AbCdEf  ")
        s.until { it.submitted }
        // A terminal: Enter is a carriage return.
        waitFor { synchronized(login.typed) { login.typed.toString() } == "4/0AbCdEf\r" }
        login.print("4/0AbCdEf\r\nFailed to authenticate with user code. Retrying...\nEnter the authorization code: ")
        val refused = s.until { it.refused }
        assertTrue(!refused.submitted)
    }

    @Test
    fun `a command that stays running is done once the sign-in file appears`() = test {
        val launcher = Launcher()
        val s = signIns(launcher)
        s.start(gemini)
        waitFor { launcher.logins.isNotEmpty() }
        val login = launcher.logins.single()
        login.print("Please visit the following URL to authorize the application:\n\nhttps://accounts.google.com/o/oauth2/v2/auth?x=1\n\nEnter the authorization code: ")
        s.until { it.phase == AgentSignIn.Phase.Waiting }
        launcher.credential = true
        s.until { it.phase == AgentSignIn.Phase.SignedIn }
        waitFor { login.stopped }
    }

    @Test
    fun `a failing command shows its own last words`() = test {
        val launcher = Launcher()
        val s = signIns(launcher)
        s.start(codex)
        waitFor { launcher.logins.isNotEmpty() }
        val login = launcher.logins.single()
        login.print("Error logging in with device code: device auth failed with status 403 Forbidden\n")
        login.exit(1)
        val failed = assertIs<AgentSignIn.Phase.Failed>(s.until { it.phase is AgentSignIn.Phase.Failed }.phase)
        assertEquals("Error logging in with device code: device auth failed with status 403 Forbidden", failed.message)
        assertEquals(1, failed.code)
    }

    @Test
    fun `Cancel stops the command`() = test {
        val launcher = Launcher()
        val s = signIns(launcher)
        s.start(codex)
        waitFor { launcher.logins.isNotEmpty() }
        s.cancel()
        s.until { it.phase == AgentSignIn.Phase.Cancelled }
        waitFor { launcher.logins.single().stopped }
    }

    @Test
    fun `starting another agent's sign-in while the first one's login is still stopping leaves the new login alone`() = test {
        val launcher = Launcher()
        val s = signIns(launcher)
        s.start(codex)
        waitFor { launcher.logins.isNotEmpty() }
        val first = launcher.logins.single()
        val stopping = kotlinx.coroutines.CompletableDeferred<Unit>()
        first.stopGate = stopping
        s.start(gemini)
        waitFor { first.stopped }
        // The first login takes its time to stop; a sign-in that didn't wait for it would start its own login meanwhile.
        delay(200)
        stopping.complete(Unit)
        waitFor { launcher.logins.size == 2 }
        val second = launcher.logins[1]
        second.print("Please visit the following URL to authorize the application:\n\nhttps://accounts.google.com/o/oauth2/v2/auth?x=1\n\nEnter the authorization code: ")
        s.until { it.agentId == gemini.id && it.prompt.flow == LoginPrompt.Flow.PASTE_CODE }
        s.submit("4/0AbCdEf")
        // The code reaches the new login, which the first one's cleanup neither stopped nor forgot.
        waitFor { synchronized(second.typed) { second.typed.toString() } == "4/0AbCdEf\r" }
        assertTrue(!second.stopped)
        s.cancel()
        waitFor { second.stopped }
    }

    @Test
    fun `a replaced login whose output never ends holds up the next sign-in only a few seconds`() = runTest {
        val launcher = Launcher()
        val s = AgentSignIns(launcher, { _, _ -> }, backgroundScope, pollMs = 20, exitGraceMs = 200)
        s.start(codex)
        runCurrent()
        val first = launcher.logins.single()
        first.outputOutlivesStop = true
        // A reader cancelled before it ever ran would let the job end at once: wait until it's blocked on the output.
        waitForReal { first.reading }
        s.start(gemini)
        runCurrent()
        waitForReal { first.stopped }
        // Its reader is still blocked on the open output, so the first job hasn't ended.
        advanceTimeBy(AgentSignIns.PREVIOUS_WAIT_MS - 1)
        runCurrent()
        assertEquals(1, launcher.logins.size)
        advanceTimeBy(2)
        runCurrent()
        waitForReal { launcher.logins.size == 2 }
        assertTrue(first.closed, "the old reader's output was closed")
        assertEquals(gemini.id, s.current.value?.agentId)
        assertTrue(s.current.value!!.running)
        s.cancel()
        first.end()
    }

    /** Waits on real time for what another thread (the output reader, Dispatchers.IO) does, up to 5 s. */
    private suspend fun kotlinx.coroutines.test.TestScope.waitForReal(test: () -> Boolean) {
        val until = System.nanoTime() + 5_000_000_000L
        while (!test() && System.nanoTime() < until) {
            runCurrent()
            // Real time on another dispatcher: the reader runs on Dispatchers.IO, outside the test's virtual clock.
            kotlinx.coroutines.withContext(Dispatchers.Default) { delay(5) }
        }
        assertTrue(test())
    }

    @Test
    fun `sign out runs the vendor's own command`() = test {
        val launcher = Launcher(credential = false)
        val s = signIns(launcher)
        assertTrue(s.signOut(codex))
        assertEquals("${AgentCatalog.CODEX}\nexec \"\$@\" logout", launcher.ran.first())
    }

    @Test
    fun `a yes-no question is answered with y or n`() = test {
        val launcher = Launcher()
        val s = signIns(launcher)
        s.start(AgentCatalog.builtIn.first { it.id == "github-copilot-cli" })
        waitFor { launcher.logins.isNotEmpty() }
        val login = launcher.logins.single()
        login.print("Store the token in plain text? (y/N) ")
        s.until { it.prompt.question != null }
        s.answer(true)
        waitFor { synchronized(login.typed) { login.typed.toString() } == "y\r" }
        assertEquals(null, s.current.value?.prompt?.question)
    }

    @Test
    fun `a login that says it's already signed in is signed in, not a failure`() = test {
        // Kiro on the phone: Locus's list said "Needs sign-in", and `kiro-cli login` answered this and exited 1.
        val launcher = Launcher(credential = false)
        val s = signIns(launcher)
        s.start(kiro)
        waitFor { launcher.logins.isNotEmpty() }
        val login = launcher.logins.single()
        login.print("error: Already logged in, please logout with kiro-cli logout first\n")
        login.exit(1)
        s.until { it.phase == AgentSignIn.Phase.SignedIn }
    }

    @Test
    fun `Kiro's sign-in, its check and its sign-out run with Alpine's Node`() = test {
        val launcher = Launcher(credential = true)
        val s = signIns(launcher)
        assertEquals(true, s.signedIn(kiro))
        s.signOut(kiro)
        s.start(kiro)
        waitFor { launcher.logins.isNotEmpty() }
        val node = "export KIRO_KAS_NODE_PATH='/usr/bin/node'; "
        assertTrue(launcher.ran.all { it.startsWith(node) }, launcher.ran.toString())
        assertTrue(launcher.started.single().first.startsWith(node))
    }

    @Test
    fun `a crashed login says so in a line, its whole output stays below`() = test {
        val launcher = Launcher()
        val s = signIns(launcher)
        s.start(codex)
        waitFor { launcher.logins.isNotEmpty() }
        val login = launcher.logins.single()
        // Copilot 1.0.122 on the phone, shortened: its musl binary aborted, then its fallback's stack trace.
        login.print("Error: Command failed: /usr/local/lib/node_modules/@github/copilot/node_modules/@github/copilot-linuxmusl-arm64/copilot terminated by signal SIGABRT\n")
        login.print("TypeError: x.cliUserArgs is not a function\n    at file:///root/.cache/copilot/pkg/linuxmusl-arm64/1.0.122/index.js:1:2\n")
        login.exit(1)
        val failed = assertIs<AgentSignIn.Phase.Failed>(s.until { it.phase is AgentSignIn.Phase.Failed }.phase)
        assertEquals("SIGABRT", failed.crash)
        assertTrue(failed.message.startsWith("Error: Command failed:"))
        assertTrue('\n' !in failed.message)
        assertTrue("cliUserArgs" in s.current.value!!.output)
    }
}
