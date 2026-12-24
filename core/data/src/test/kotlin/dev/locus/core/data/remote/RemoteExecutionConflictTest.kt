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

    @Test
    fun `an edit on the machine that keeps the size and second of Locus's upload comes back`() = runBlocking<Unit> {
        h.setUp()
        h.link()
        h.phone("a.txt").writeText("phone 2\n")
        val sameSecond = { text: String -> "touch -r a.txt ../ref && printf '$text\\n' > a.txt && touch -r ../ref a.txt" }
        val result = h.call("run_command", "command" to sameSecond("there 3"))
        assertEquals("there 3\n", h.phone("a.txt").readText(), result.content)
    }

    @Test
    fun `a file deleted on one side and changed on the other, and an old copy left there, are named in the result`() = runBlocking<Unit> {
        h.setUp()
        h.link()
        h.phone("a.txt").delete()
        h.machine("a.txt").writeText("changed there, longer\n")
        h.phone("src/main.py").writeText("print('changed on the phone')\n")
        h.machine("src/main.py").delete()
        h.machine(".locus-old-1-x.txt").writeText("an old copy\n")
        val result = h.call("run_command", "command" to "true").content
        assertTrue("so the machine's version was kept and comes back to the phone: a.txt. Tell the user." in result, result)
        assertTrue("so the phone's version is kept and is copied there again: src/main.py. Tell the user." in result, result)
        assertTrue("are never synced: .locus-old-1-x.txt." in result, result)
        assertEquals("changed there, longer\n", h.phone("a.txt").readText())
        assertEquals("print('changed on the phone')\n", h.machine("src/main.py").readText())
    }

    @Test
    fun `an edit on the phone while its copy goes to the trash is kept there and named`() = runBlocking<Unit> {
        h.setUp()
        h.link()
        var edit: (() -> Unit)? = null
        // The workspace asks the time as it starts a copy for the trash: the edit lands right then.
        val workspace = dev.locus.core.agent.tools.Workspace(h.graph.workspace.base, File(h.dir, "trash"), clock = {
            edit?.also { edit = null }?.invoke()
            System.currentTimeMillis()
        })
        val remote = RemoteExecution(h.graph.settingsRepository, h.graph.ssh, workspace, h.graph.changes, h.graph.secrets, h.graph.context)
        val target = dev.locus.core.agent.tools.RemoteTarget(h.project.id, "h1", "build", h.remoteFolder.path, h.project.folder)
        edit = { h.phone("a.txt").writeText("edited just now\n") }
        val run = remote.run(target, "echo 'made there' > a.txt", "/workspace", 30_000, null)
        assertEquals(null, edit)
        assertTrue("IMPORTANT: 1 file changed on both" in run.syncNote, run.syncNote)
        assertEquals("made there\n", h.phone("a.txt").readText())
        assertEquals(listOf("edited just now\n"), workspace.trashEntries().map { workspace.trashPayload(it.id)!!.readText() })
    }
}
