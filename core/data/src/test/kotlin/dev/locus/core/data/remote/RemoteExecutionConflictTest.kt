package dev.locus.core.data.remote

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A file changed on both the phone and the machine, end to end (#808): the machine's version stays, the phone's is in
 * the workspace trash, the agent is told once in a paragraph that opens the sync note, and the user's
 * [RemoteExecution.conflicts] keep it, also across a restart, until dismissed.
 */
class RemoteExecutionConflictTest {
    private val h = RemoteHarness()

    @After
    fun tearDown() = h.close()

    private suspend fun changedOnBoth() {
        h.setUp()
        h.link()
        h.phone("a.txt").writeText("phone version\n")
        h.machine("a.txt").writeText("machine version, longer\n")
    }

    private val stateDir get() = File(h.graph.context.filesDir, dev.locus.core.data.backup.PendingRestore.REMOTE_SYNC_DIR)

    @Test
    fun `run_command keeps the machine's version, trashes the phone's and says so first, once`() = runBlocking<Unit> {
        changedOnBoth()
        val result = h.call("run_command", "command" to "cat a.txt")
        assertTrue("machine version, longer" in result.content, result.content)
        assertEquals("machine version, longer\n", h.phone("a.txt").readText())
        assertEquals(listOf("phone version\n"), h.trashed("a.txt"))
        val paragraph = listOf(
            "changes come back after. \n\nIMPORTANT: 1 file changed on both the phone and build since the last sync: a.txt.",
            "The command ran with build's version of it, not the phone's.",
            "build's version is now in the project. The phone's version is safe in the workspace trash; nothing was lost.",
            "Tell the user, and compare the two versions before editing these files again.\n\n",
        ).joinToString("\n")
        assertTrue(paragraph in result.content, result.content)

        val again = h.call("run_command", "command" to "true")
        assertFalse("IMPORTANT" in again.content, "told once: ${again.content}")
    }

    @Test
    fun `a file changed on both that the sync back doesn't bring is still named, as still on the phone`() = runBlocking<Unit> {
        changedOnBoth()
        // Deleted on the machine by the command: nothing comes back for it, and the phone's edit stays.
        val result = h.call("run_command", "command" to "cat a.txt; rm a.txt")
        assertTrue("IMPORTANT: 1 file changed on both the phone and build since the last sync: a.txt." in result.content, result.content)
        assertTrue("The command ran with build's version of it, not the phone's." in result.content, result.content)
        assertTrue("The phone's version is still on the phone and wasn't copied to build." in result.content, result.content)
        assertEquals("phone version\n", h.phone("a.txt").readText())
        assertEquals(emptyList(), h.trash())
    }

    @Test
    fun `conflicts are kept for the user across a restart until dismissed`() = runBlocking<Unit> {
        changedOnBoth()
        h.call("run_command", "command" to "true")
        val shown = withTimeout(10_000) { h.graph.remote.conflicts.first { h.project.id in it } }.getValue(h.project.id)
        assertEquals("build", shown.alias)
        assertEquals(listOf("a.txt"), shown.paths.map { it.substringAfterLast('/') })

        // A new process: the same folder, read again.
        val restarted = RemoteExecution(h.graph.settingsRepository, h.graph.ssh, h.graph.workspace, h.graph.changes, h.graph.secrets, h.graph.context)
        val reloaded = withTimeout(10_000) { restarted.conflicts.first { h.project.id in it } }.getValue(h.project.id)
        assertEquals(shown, reloaded)
        restarted.dismissConflicts(h.project.id)
        assertEquals(emptyMap(), restarted.conflicts.value)
        assertEquals(emptyList(), stateDir.listFiles { f -> f.name.endsWith(".conflicts.json") }.orEmpty().toList())
    }

    @Test
    fun `a service started over a file changed on both runs with the machine's, and stopping it brings that back`() = runBlocking<Unit> {
        changedOnBoth()
        val started = h.call("linux_service_start", "name" to "web", "command" to "cat a.txt; sleep 30")
        assertTrue("IMPORTANT: 1 file changed on both the phone and build since the last sync: a.txt." in started.content, started.content)
        assertTrue("The service runs with build's version of it, not the phone's." in started.content, started.content)
        assertTrue("The phone's version is still on the phone and wasn't copied to build." in started.content, started.content)
        assertEquals("phone version\n", h.phone("a.txt").readText())
        assertEquals(emptyList(), h.trash())

        val stopped = h.call("linux_service_stop", "name" to "web")
        assertTrue("IMPORTANT: 1 file changed on both" in stopped.content, stopped.content)
        assertTrue("build's version is now in the project. The phone's version is safe in the workspace trash" in stopped.content, stopped.content)
        assertEquals("machine version, longer\n", h.phone("a.txt").readText())
        assertEquals(listOf("phone version\n"), h.trashed("a.txt"))
    }
}
