package dev.locus.core.data.remote

import dev.locus.core.agent.ToolException
import dev.locus.core.agent.tools.RemoteJobs
import dev.locus.core.agent.tools.RemoteTarget
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The names, folder and script of the jobs [RemoteExecution] starts on a machine. */
class RemoteJobScriptTest {
    @Test
    fun `job ids are per project, and cwd maps into the synced folder`() {
        val a = RemoteTarget("project-a", "h", "build", "/home/me/locus/a", "projects/a")
        val b = a.copy(projectId = "project-b")
        val web = RemoteExecution.serviceId(a, "Web Server!")
        assertTrue(RemoteJobs.isValidId(web) && web.endsWith("-s-web-server"), web)
        assertFalse(web == RemoteExecution.serviceId(b, "Web Server!"))
        assertEquals("/home/me/locus/a", RemoteExecution.remoteCwd(a.folder, "/workspace"))
        assertEquals("/home/me/locus/a/app", RemoteExecution.remoteCwd(a.folder, "/workspace/app/"))
        assertEquals("/home/me/locus/a/app", RemoteExecution.remoteCwd(a.folder, "app"))
        assertEquals("/tmp", RemoteExecution.remoteCwd(a.folder, "/tmp"))
    }

    @Test
    fun `a job probe is read back`() {
        val p = RemoteJobs.Probe.parse("done 3 1700000100 1700000000 new\n/home/me\n")!!
        assertTrue(p.done)
        assertEquals(3, p.exitCode)
        assertEquals(100, p.now - p.startedAt)
        assertFalse(p.seen)
        assertEquals("/home/me", p.home)
        assertNull(RemoteJobs.Probe.parse("garbage"))
    }

    @Test
    fun `the job script passes the folder and the machine's name to the shell only as text`() {
        val tmp = java.nio.file.Files.createTempDirectory("script").toFile()
        try {
            val marker = File(tmp, "pwned")
            val alias = "box\$(touch ${marker.path})`touch ${marker.path}`\"'"
            listOf(
                "/no/such/\$(touch ${marker.path})",
                "/no/such/`touch ${marker.path}`",
                "/no/such/a\"b",
                "/no/such/it's",
                "~/no/such/\$(touch ${marker.path})",
            ).forEach { cwd ->
                val script = RemoteExecution.script("/home/me/locus/a", alias, cwd, "echo ran")
                val p = ProcessBuilder("/bin/sh", "-c", script).directory(tmp).redirectErrorStream(true)
                    .apply { environment()["HOME"] = tmp.path }.start()
                val out = p.inputStream.bufferedReader().readText()
                assertEquals(97, p.waitFor(), out)
                assertEquals("Locus: the folder $cwd doesn't exist on $alias.", out.lines().first { it.startsWith("Locus:") })
                assertFalse("ran" in out.lines(), out)
                assertFalse(marker.exists(), "ran on the shell: $cwd")
            }
            listOf("/tmp/a\nb", "/tmp/a\rb", "/tmp/a\u0000b", "/tmp/\u001b[2J").forEach { cwd ->
                assertFailsWith<ToolException>(cwd) { RemoteExecution.script("/home/me/locus/a", "build", cwd, "echo ran") }
            }
        } finally {
            dev.locus.core.model.FileTrees.delete(tmp)
        }
    }
}
