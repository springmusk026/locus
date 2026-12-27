package dev.locus.core.data.remote

import dev.locus.core.data.diagnostics.StorageMeter
import dev.locus.core.model.FileTrees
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.OutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Reading a followed job's log (docs/design/remote-execution.md, "Following a job"). */
class RemoteJobLogTest {
    @get:Rule val tmp = TemporaryFolder()

    /** A machine with one log, which gains [grows] each time it's read; [read] counts what was sent. */
    private class Machine(var log: ByteArray, private val grows: ByteArray = ByteArray(0)) : RemoteFs {
        var read = 0L
        var now = 0L

        override suspend fun stat(path: String) = RemoteStat(log.size.toLong(), 0, false)

        override suspend fun readFrom(path: String, offset: Long, maxBytes: Int): ByteArray {
            val part = log.copyOfRange(offset.toInt(), minOf(log.size, offset.toInt() + maxBytes))
            read += part.size
            now += 1_000
            log += grows
            return part
        }

        override suspend fun remove(path: String) = error("unused")
        override suspend fun list(dir: String) = error("unused")
        override suspend fun upload(path: String, source: () -> java.io.InputStream, executable: Boolean) = error("unused")
        override suspend fun download(path: String, sink: OutputStream, maxBytes: Long) = error("unused")
        override suspend fun mkdirs(path: String) = error("unused")
    }

    private fun log(machine: Machine) = RemoteJobLog(tmp.newFile()) { machine.now }

    private fun RemoteJobLog.text() = shown { it }.text

    @Test
    fun `a job that writes all the time doesn't keep the reader`() = runTest {
        val m = Machine("start\n".toByteArray(), grows = "more\n".toByteArray())
        val log = log(m)
        log.pull(m, "log", deadline = 60_000, ended = false)
        assertEquals("start\n", log.text())
        log.pull(m, "log", deadline = 60_000, ended = false)
        assertEquals("start\nmore\n", log.text())
    }

    @Test
    fun `past the deadline only the end of a long log is read, and it is there`() = runTest {
        val m = Machine(ByteArray(3_000_000) { 'x'.code.toByte() } + "BUILD FAILED\n".toByteArray())
        val log = log(m)
        log.pull(m, "log", deadline = 500, ended = true)
        assertTrue(m.read <= 2 * RemoteJobLog.CHUNK, "${m.read}")
        val shown = log.shown { it }
        assertTrue(shown.cut && log.capped)
        assertTrue(shown.text.startsWith("xxx") && shown.text.endsWith("BUILD FAILED\n"))
    }

    @Test
    fun `a short start read before the deadline is shown when much more comes after it`() = runTest {
        val m = Machine("$ make\nfirst error\n".toByteArray())
        val log = log(m)
        log.pull(m, "log", deadline = 60_000, ended = false)
        m.now = 60_000
        m.log += ByteArray(3_000_000) { 'x'.code.toByte() } + "BUILD FAILED\n".toByteArray()
        log.pull(m, "log", deadline = 60_000, ended = true)
        assertTrue(m.read <= 2 * RemoteJobLog.CHUNK + 100, "${m.read}")
        val shown = log.shown { it }
        assertTrue(shown.cut && log.capped)
        assertTrue(shown.text.startsWith("$ make\nfirst error\nxxx"), shown.text.take(60))
        assertEquals(RemoteJobLog.HALF, shown.text.substringBefore("\n…[output").length)
        assertTrue(shown.text.endsWith("BUILD FAILED\n"))
    }

    @Test
    fun `past what is saved, only the end is read`() = runTest {
        val m = Machine(ByteArray(30_000_000) { 'x'.code.toByte() } + "done\n".toByteArray())
        val log = log(m)
        log.pull(m, "log", deadline = Long.MAX_VALUE, ended = true)
        assertTrue(m.read <= RemoteJobLog.MAX_SAVED + 2 * RemoteJobLog.CHUNK, "${m.read}")
        assertTrue(log.text().endsWith("done\n"))
    }

    @Test
    fun `a character that arrives in two reads is whole`() = runTest {
        val all = "héllo → 😀 end".toByteArray()
        for (cut in 1 until all.size) {
            val m = Machine(all.copyOf(cut))
            val log = log(m)
            log.pull(m, "log", deadline = Long.MAX_VALUE, ended = false)
            assertFalse('\uFFFD' in log.text(), "$cut: ${log.text()}")
            m.log = all
            log.pull(m, "log", deadline = Long.MAX_VALUE, ended = true)
            assertEquals("héllo → 😀 end", log.text())
        }
    }

    @Test
    fun `a log that ends midway through a character shows it as unreadable`() = runTest {
        val m = Machine("ab".toByteArray() + 0xE2.toByte())
        val log = log(m)
        log.pull(m, "log", deadline = Long.MAX_VALUE, ended = true)
        assertEquals("ab\uFFFD", log.text())
    }

    @Test
    fun `vault values are scrubbed whole at every place a log can be cut`() = runTest {
        val secret = "vault-value-" + "0123456789abcdef".repeat(4)
        val kept = RemoteJobLog.HALF + RemoteJobLog.MARGIN
        // Around the start's cut, what memory holds, and the end's cut, in a log of 200,000 characters.
        for (edge in listOf(RemoteJobLog.HALF, kept, LENGTH - kept, LENGTH - RemoteJobLog.HALF)) {
            for (into in listOf(1, secret.length / 2, secret.length - 1)) {
                val at = edge - into
                val m = Machine((".".repeat(at) + secret + ".".repeat(LENGTH - at - secret.length)).toByteArray())
                val log = log(m)
                log.pull(m, "log", deadline = Long.MAX_VALUE, ended = true)
                val shown = log.shown { it.replace(secret, "[secret]") }
                assertTrue(shown.cut)
                assertNull(Regex("\\d|vault").find(shown.text)?.value, "$edge/$into")
            }
        }
    }

    @Test
    fun `a log a little longer than memory holds apart is shown with its start and end`() = runTest {
        val m = Machine(("a".repeat(20_000) + "b".repeat(20_000)).toByteArray())
        val log = log(m)
        log.pull(m, "log", deadline = Long.MAX_VALUE, ended = true)
        val shown = log.shown { it }
        assertTrue(shown.cut)
        assertEquals("a".repeat(15_000) + "\n…[output truncated]…\n" + "b".repeat(15_000), shown.text)
        assertEquals(40_000, log.spooled { it }?.length)
        assertFalse(log.capped)
    }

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
            val running = launch(Dispatchers.Default) { h.call("run_command", "command" to "sleep 3; echo three") }
            withTimeout(20_000) { while (logs.listFiles().isNullOrEmpty()) delay(20) }
            StorageMeter.clearCaches(h.graph.context.cacheDir, System.currentTimeMillis())
            assertTrue(logs.isDirectory)
            running.join()
        }
    }

    @Test
    fun `a log whose file is gone is still shown, and there is no whole one to save`() = runTest {
        val m = Machine(("a".repeat(20_000) + "b".repeat(20_000)).toByteArray())
        val file = tmp.newFile()
        val log = RemoteJobLog(file) { m.now }
        log.pull(m, "log", deadline = Long.MAX_VALUE, ended = false)
        assertTrue(file.delete())
        m.log += "the end\n".toByteArray()
        log.pull(m, "log", deadline = Long.MAX_VALUE, ended = true)
        assertTrue(log.shown { it }.text.endsWith("the end\n"))
        assertNull(log.spooled { it })
        log.close()
    }

    @Test
    fun `a command whose log was cleared from the cache while it ran still gives its result, without the saved output line`() = runBlocking<Unit> {
        RemoteHarness().use { h ->
            h.setUp()
            h.link()
            val folder = File(h.graph.context.cacheDir, "remote-sync")
            val command = "seq 1 20000; sleep 3; echo the end"
            val out = { File(h.graph.workspace.base, "projects/app/.locus/out").walkTopDown().filter { it.isFile }.count() }
            val running = async(Dispatchers.Default) { h.call("run_command", "command" to command) }
            withTimeout(WAIT_MS) { while (File(folder, "logs").listFiles().orEmpty().none { it.length() > 0 }) delay(20) }
            FileTrees.delete(folder)
            val result = running.await()
            assertFalse(result.isError, result.content)
            assertTrue("the end" in result.content && "output truncated" in result.content, result.content.takeLast(500))
            assertNull(result.savedTo)
            assertEquals(0, out())

            // Nothing cleared: the same output is saved whole.
            val again = h.call("run_command", "command" to command.replace("sleep 3", "sleep 0"))
            assertTrue(again.savedTo != null && out() == 1, again.content.takeLast(500))
        }
    }

    @Test
    fun `a command that runs for long keeps its folder marked as in use`() = runBlocking<Unit> {
        RemoteHarness().use { h ->
            h.setUp()
            h.link()
            val folder = File(h.graph.context.cacheDir, "remote-sync")
            val running = async(Dispatchers.Default) { h.call("run_command", "command" to "seq 1 20000; sleep 6; echo three") }
            // Its first output is here, so nothing else (the sync before it) touches the folder any more.
            withTimeout(WAIT_MS) { while (File(folder, "logs").listFiles().orEmpty().none { it.length() > 0 }) delay(20) }
            // As if it had started long ago: marked again while it runs, not only by the sync after it.
            folder.setLastModified(System.currentTimeMillis() - 2 * StorageMeter.IN_USE_MS)
            withTimeout(WAIT_MS / 6) { while (System.currentTimeMillis() - folder.lastModified() > StorageMeter.IN_USE_MS) delay(20) }
            StorageMeter.clearCaches(h.graph.context.cacheDir, System.currentTimeMillis())
            assertTrue(File(folder, "logs").listFiles().orEmpty().isNotEmpty())
            assertTrue("three" in running.await().content)
        }
    }

    private companion object {
        const val WAIT_MS = 20_000L
        const val LENGTH = 200_000
    }
}
