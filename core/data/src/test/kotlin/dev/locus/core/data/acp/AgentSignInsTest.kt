package dev.locus.core.data.acp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
            override fun read(b: ByteArray, off: Int, len: Int): Int {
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
        override suspend fun stop() {
            stopped = true
            chunks.put(ByteArray(0))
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
    private val gemini = AgentCatalog.builtIn.first { it.id == "gemini" }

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
        assertEquals("exec codex-acp cli login --device-auth", launcher.started.single().first)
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
    fun `sign out runs the vendor's own command`() = test {
        val launcher = Launcher(credential = false)
        val s = signIns(launcher)
        assertTrue(s.signOut(codex))
        assertEquals("codex-acp cli logout", launcher.ran.first())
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
}
