package dev.locus.core.data.remote

import dev.locus.core.data.diagnostics.StorageMeter
import dev.locus.core.model.FileTrees
import dev.locus.core.remote.RemoteJobLog
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A followed command's log as [RemoteExecution] keeps it, and what the chat shows of what runs. [RemoteJobLog] itself is tested in core/remote. */
class RemoteCommandLogTest {
    @Test
    fun `the chip follows what still runs when commands overlap`() = runTest {
        val remote = TestGraph(backgroundScope).remote
        val a = CompletableDeferred<Unit>()
        val b = CompletableDeferred<Unit>()
        launch { remote.busy("p", RemoteActivity.RUNNING) { a.await() } }
        runCurrent()
        launch { remote.busy("p", RemoteActivity.SYNCING) { b.await() } }
        runCurrent()
        assertEquals(RemoteActivity.SYNCING, remote.activity.value["p"])
        a.complete(Unit)
        runCurrent()
        assertEquals(RemoteActivity.SYNCING, remote.activity.value["p"])
        b.complete(Unit)
        runCurrent()
        assertNull(remote.activity.value["p"])
    }

    @Test
    fun `commands run after the cache was cleared, and a command marks its folder as in use`() = runBlocking<Unit> {
        RemoteHarness().use { h ->
            h.setUp()
            h.link()
            val folder = File(h.graph.context.cacheDir, "remote-sync")
            assertTrue("one" in h.call("run_command", "command" to "echo one").content)
            assertTrue(File(folder, "logs").isDirectory)
            FileTrees.delete(folder)
            val again = h.call("run_command", "command" to "echo two")
            assertTrue(!again.isError && "two" in again.content, again.content)

            // The folder is old and a command has just started: clearing caches leaves it.
            val logs = File(folder, "logs")
            folder.setLastModified(System.currentTimeMillis() - 2 * StorageMeter.IN_USE_MS)
            val release = File(h.dir, "release")
            val running = launch(Dispatchers.Default) { h.call("run_command", "command" to "${until(release)}; echo three") }
            withTimeout(20_000) { while (logs.listFiles().isNullOrEmpty()) delay(20) }
            StorageMeter.clearCaches(h.graph.context.cacheDir, System.currentTimeMillis())
            assertTrue(logs.isDirectory)
            release.createNewFile()
            running.join()
        }
    }

    @Test
    fun `a command whose log was cleared from the cache while it ran still gives its result, without the saved output line`() = runBlocking<Unit> {
        RemoteHarness().use { h ->
            h.setUp()
            h.link()
            val folder = File(h.graph.context.cacheDir, "remote-sync")
            val release = File(h.dir, "release")
            val command = "seq 1 20000; ${until(release)}; echo the end"
            val out = { File(h.graph.workspace.base, "projects/app/.locus/out").walkTopDown().filter { it.isFile }.count() }
            val running = async(Dispatchers.Default) { h.call("run_command", "command" to command) }
            withTimeout(WAIT_MS) { while (File(folder, "logs").listFiles().orEmpty().none { it.length() > 0 }) delay(20) }
            FileTrees.delete(folder)
            release.createNewFile()
            val result = running.await()
            assertFalse(result.isError, result.content)
            assertTrue("the end" in result.content && "output truncated" in result.content, result.content.takeLast(500))
            assertNull(result.savedTo)
            assertEquals(0, out())

            // Nothing cleared: the same output is saved whole.
            val again = h.call("run_command", "command" to command)
            assertTrue(again.savedTo != null && out() == 1, again.content.takeLast(500))
        }
    }

    @Test
    fun `a command that runs for long keeps its folder marked as in use`() = runBlocking<Unit> {
        RemoteHarness().use { h ->
            h.setUp()
            h.link()
            val folder = File(h.graph.context.cacheDir, "remote-sync")
            val release = File(h.dir, "release")
            val running = async(Dispatchers.Default) { h.call("run_command", "command" to "seq 1 20000; ${until(release)}; echo three") }
            // Its first output is here, so nothing else (the sync before it) touches the folder any more.
            withTimeout(WAIT_MS) { while (File(folder, "logs").listFiles().orEmpty().none { it.length() > 0 }) delay(20) }
            // As if it had started long ago: marked again while it runs, not only by the sync after it.
            folder.setLastModified(System.currentTimeMillis() - 2 * StorageMeter.IN_USE_MS)
            withTimeout(WAIT_MS / 6) { while (System.currentTimeMillis() - folder.lastModified() > StorageMeter.IN_USE_MS) delay(20) }
            StorageMeter.clearCaches(h.graph.context.cacheDir, System.currentTimeMillis())
            assertTrue(File(folder, "logs").listFiles().orEmpty().isNotEmpty())
            release.createNewFile()
            assertTrue("three" in running.await().content)
        }
    }

    /** A command that runs until [release] is there, so that none of these races a fixed pause. */
    private fun until(release: File) = "while [ ! -f '${release.path}' ]; do sleep 0.05; done"

    private companion object {
        const val WAIT_MS = 20_000L
    }
}
