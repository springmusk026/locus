package dev.locus.core.data.remote

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A sync cut off midway, end to end (#808): the real RemoteExecution, tools and SSH server. A folder that can't be
 * written stops the sync partway; once it's fixed, an edit made on the phone since must reach the machine, the
 * command must see it, and nothing may go to the trash. Before #808 the files copied before the failure were unknown
 * to the state, so the machine's old copy was kept and the edit went to the trash.
 */
class RemoteExecutionInterruptedTest {
    private val h = RemoteHarness()

    @Before
    fun notRoot() = RemoteHarness.assumeNotRoot()

    @After
    fun tearDown() = h.close()

    @Test
    fun `an edit after a sync up that failed midway reaches the machine`() = runBlocking<Unit> {
        h.setUp()
        h.link()
        h.manyOnPhone("zz/b.txt")
        h.machine("zz").apply { mkdirs(); setWritable(false) }
        assertNull(h.failing("run_command", "command" to "echo should-not-run"), "the sync up fails")
        assertEquals("phone 0\n", h.machine("f00.txt").readText(), "copied before the failure")

        h.machine("zz").setWritable(true)
        h.phone("f00.txt").writeText("edited on the phone after the failure\n")
        val result = h.call("run_command", "command" to "cat f00.txt")
        assertTrue("edited on the phone after the failure" in result.content, result.content)
        assertEquals("edited on the phone after the failure\n", h.machine("f00.txt").readText())
        assertEquals("edited on the phone after the failure\n", h.phone("f00.txt").readText())
        assertEquals("last\n", h.machine("zz/b.txt").readText())
        assertEquals(emptyList(), h.trash())
    }

    @Test
    fun `an edit of a pulled file after a sync back that failed midway reaches the machine`() = runBlocking<Unit> {
        h.setUp()
        h.link()
        // The command makes 20 files, then one in a folder the phone can't write.
        h.phone("zz").apply { mkdirs(); setWritable(false) }
        val make = "for i in 00 01 02 03 04 05 06 07 08 09 10 11 12 13 14 15 16 17 18 19; do echo pulled \$i > f\$i.txt; done; mkdir -p zz; echo x > zz/x.txt"
        assertNull(h.failing("run_command", "command" to make), "the sync back fails")
        assertEquals("pulled 00\n", h.phone("f00.txt").readText(), "brought back before the failure")
        assertTrue("projects/app/f00.txt" in h.changedPaths(), "what was brought back is on the changes card")

        h.phone("zz").setWritable(true)
        h.phone("f00.txt").writeText("edited on the phone after the failure\n")
        val result = h.call("run_command", "command" to "cat f00.txt")
        assertTrue("edited on the phone after the failure" in result.content, result.content)
        assertEquals("edited on the phone after the failure\n", h.machine("f00.txt").readText())
        assertEquals("edited on the phone after the failure\n", h.phone("f00.txt").readText())
        assertEquals("x\n", h.phone("zz/x.txt").readText())
        assertEquals(emptyList(), h.trash())
    }

    @Test
    fun `a link cut off midway and tried again after an edit keeps the edit`() = runBlocking<Unit> {
        h.setUp()
        h.manyOnPhone("zz/b.txt")
        h.machine("zz").apply { mkdirs(); setWritable(false) }
        assertTrue(runCatching { h.link() }.isFailure, "the link fails")
        assertEquals("phone 0\n", h.machine("f00.txt").readText())

        h.machine("zz").setWritable(true)
        h.phone("f00.txt").writeText("edited before the retry\n")
        h.link()
        assertEquals("edited before the retry\n", h.machine("f00.txt").readText())
        assertEquals("edited before the retry\n", h.phone("f00.txt").readText())
        assertEquals("last\n", h.machine("zz/b.txt").readText())
        assertEquals(emptyList(), h.trash())
        assertEquals(h.remoteFolder.path, h.graph.settingsRepository.current().projectRemotes[h.project.id]?.folder)
    }

    @Test
    fun `a failed link to another folder leaves the current link's sync as it was`() = runBlocking<Unit> {
        h.setUp()
        h.link()
        val other = java.io.File(h.sshHome, "locus/other").apply { mkdirs(); setWritable(false) }
        assertTrue(runCatching { h.link("~/locus/other") }.isFailure, "the link to the other folder fails")
        assertEquals(h.remoteFolder.path, h.graph.settingsRepository.current().projectRemotes[h.project.id]?.folder)

        other.setWritable(true)
        h.phone("a.txt").writeText("edited after the failed link\n")
        val result = h.call("run_command", "command" to "cat a.txt")
        assertTrue("edited after the failed link" in result.content, result.content)
        assertEquals("edited after the failed link\n", h.machine("a.txt").readText())
        assertEquals(emptyList(), h.trash())
    }
}
