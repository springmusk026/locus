package dev.locus.core.linux

import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Variables a caller asks for (a coding agent's terminal, a local MCP server's keys, a sign-in's flags)
 * are for the program in Linux, never for proot or Android's loader, which run as Locus outside the
 * sandbox (#538): `LD_PRELOAD` on proot would load a workspace library into it.
 */
class GuestEnvironmentTest {
    private val guest = GuestLaunch(
        ProotArgs.Paths("/app/lib/libproot.so", "/data/linux/alpine", "/data/linux/tmp", "/data/workspace", "/data/linux/proc-fakes", "/data/linux/proc-shadow"),
        listOf("stat"),
        hiddenPids = emptySet(),
        hiddenDevices = emptyList(),
    )
    private val base = mapOf("PROOT_LOADER" to "/lib/loader", "LD_LIBRARY_PATH" to "/app/lib", "HOME" to "/root", "PATH" to "/bin")

    /** Runs [launch]'s guest command line through this machine's `sh`, with exactly proot's environment, and returns what it printed. */
    private fun runGuestLine(launch: GuestLaunch.Piped): String {
        val shell = launch.argv.indexOf("/bin/sh")
        val process = ProcessBuilder(launch.argv.drop(shell)).apply {
            environment().clear()
            environment().putAll(launch.environment)
            directory(File(System.getProperty("java.io.tmpdir")))
            redirectErrorStream(true)
        }.start()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        return process.inputStream.bufferedReader().readText()
    }

    @Test
    fun `no caller variable is set on proot itself`() {
        val extra = mapOf("LD_PRELOAD" to "/data/user/0/dev.locus/files/workspace/x.so", "PROOT_NO_SECCOMP" to "1", "LD_AUDIT" to "/x.so", "API_KEY" to "k")
        val launch = guest.piped("ls", "/workspace", extra, base)
        extra.keys.forEach { assertTrue(it !in launch.environment, "$it reached proot's environment") }
        base.forEach { (k, v) -> assertEquals(v, launch.environment[k]) }
        // Only base and the inert carriers, whose values are never on a command line.
        assertTrue((launch.environment.keys - base.keys).all { it.startsWith(GuestLaunch.CARRIER) })
        extra.values.filter { it.length > 8 }.forEach { v -> assertTrue(launch.argv.none { v in it }, "a value is on the command line") }
    }

    @Test
    fun `without variables the command and environment are the plain ones`() {
        val launch = guest.piped("ls -l", "/workspace", emptyMap(), base)
        assertEquals(guest.command("ls -l", "/workspace"), launch.argv)
        assertEquals(base, launch.environment)
    }

    @Test
    fun `bad names, proot's own names and carrier names are dropped`() {
        val launch = guest.piped("ls", "/workspace", mapOf("1BAD" to "x", "A-B" to "x", "PATH" to "/evil", "${GuestLaunch.CARRIER}0" to "x", "A;id" to "x"), base)
        assertEquals(base, launch.environment)
        assertEquals(guest.command("ls", "/workspace"), launch.argv)
    }

    @Test
    fun `the command sees the variables as its own, values untouched, carriers gone`() {
        val tricky = "it's \$HOME; `id` \"q\" \$(echo no)\nline2"
        // Not LD_PRELOAD itself here: the test machine's own loader would act on it for the test's sh.
        val extra = mapOf("AGENT_LIB" to "/workspace/x.so", "TRICKY" to tricky, "IFS" to "x")
        val launch = guest.piped("printf '%s|' \"\$AGENT_LIB\" \"\$TRICKY\" \"\${LOCUS_GUEST_0-gone}\" \"\$0\"", "/workspace", extra, base)
        assertEquals("/workspace/x.so|$tricky|gone|/bin/sh|", runGuestLine(launch))
    }

    @Test
    fun `a readonly name doesn't stop the command`() {
        val launch = guest.piped("echo ran", "/workspace", mapOf("PPID" to "1", "OK" to "1"), base)
        assertEquals("ran\n", runGuestLine(launch))
    }
}
