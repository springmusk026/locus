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

    @Test
    fun `no caller variable is set on proot itself`() {
        val extra = mapOf("LD_PRELOAD" to "/data/user/0/dev.locus/files/workspace/x.so", "PROOT_NO_SECCOMP" to "1", "LD_AUDIT" to "/x.so", "API_KEY" to "k")
        val launch = guest.piped("ls", "/workspace", extra, base)
        assertEquals(base.keys + GuestLaunch.GUEST_ENV, launch.environment.keys)
        extra.keys.forEach { assertTrue(it !in launch.environment, "$it reached proot's environment") }
        base.forEach { (k, v) -> assertEquals(v, launch.environment[k]) }
    }

    @Test
    fun `without variables the command and environment are the plain ones`() {
        val launch = guest.piped("ls -l", "/workspace", emptyMap(), base)
        assertEquals(guest.command("ls -l", "/workspace"), launch.argv)
        assertEquals(base, launch.environment)
    }

    @Test
    fun `bad names and proot's own names are dropped`() {
        assertNull(GuestLaunch.guestExports(mapOf("1BAD" to "x", "A-B" to "x", "PATH" to "/evil", GuestLaunch.GUEST_ENV to "x"), base))
    }

    @Test
    fun `the guest shell sets the variables, quoted, then forgets the carrier`() {
        val extra = mapOf("LD_PRELOAD" to "/workspace/x.so", "TRICKY" to "it's \$HOME; `id` \"q\"\nline2")
        val launch = guest.piped("printf '%s\\n' \"\$LD_PRELOAD\" \"\$TRICKY\" \"[\${LOCUS_GUEST_ENV-unset}]\"", "/workspace", extra, base)
        // Run the same `sh -c` line the guest would, with proot's environment, on this machine's sh.
        val line = launch.argv.last()
        assertEquals("-c", launch.argv[launch.argv.size - 2])
        val process = ProcessBuilder("/bin/sh", "-c", line).apply {
            environment().clear()
            environment().putAll(launch.environment)
            directory(File(System.getProperty("java.io.tmpdir")))
            redirectErrorStream(true)
        }.start()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        val out = process.inputStream.bufferedReader().readText()
        assertEquals("/workspace/x.so\nit's \$HOME; `id` \"q\"\nline2\n[unset]\n", out)
    }
}
