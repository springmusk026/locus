package dev.locus.core.data.export

import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What's shared is scrubbed with the vault, and its copies in cache/exports don't linger (#683). */
class ShareCopiesTest {
    @get:Rule val temp = TemporaryFolder()

    private var now = 10 * ShareCopies.MAX_AGE_MS
    private val vaultValue = "quiet morning tea forty two"

    private fun TestScope.copies(vault: suspend () -> Collection<String> = { listOf(vaultValue) }) =
        ShareCopies({ temp.root }, vault, { now }, StandardTestDispatcher(testScheduler))

    private fun exports() = File(temp.root, ShareCopies.DIR)

    private fun leave(name: String): File = File(exports().apply { mkdirs() }, name).apply { writeText("x") }

    // Built from pieces so a secret scanner doesn't flag the test file.
    private val awsSecret = "wJalrXUtnFEMI/K7MDENG/" + "bPxRfiCYFAKEFAKEKEY"
    private val secrets = listOf(awsSecret, "hunter2hunter2", "s3cr3t-db-pass", vaultValue)
    private val text = "aws_secret_access_key = $awsSecret\n{\"secretAccessKey\":\"$awsSecret\"}\n" +
        "password=hunter2hunter2\nDB_PASSWORD=s3cr3t-db-pass\nthe vault holds $vaultValue\n"

    @Test
    fun `the scrubber takes the vault's values and every pattern, as redacted`() = runTest {
        val out = copies().scrubber().scrub(text)
        for (s in secrets) assertFalse(s in out, "$s left in: $out")
        assertTrue("DB_PASSWORD=[redacted]" in out && "the vault holds [redacted]" in out, out)
        assertFalse("[secret]" in out, out)
    }

    @Test
    fun `a vault that can't be read still leaves the patterns`() = runTest {
        val out = copies(vault = { error("locked") }).scrubber().scrub(text)
        assertFalse("hunter2hunter2" in out || awsSecret in out, out)
    }

    @Test
    fun `the full-text copy is scrubbed and lands in exports`() = runTest {
        val source = temp.newFile("item.txt").apply { writeText(text) }
        val copy = copies().copyScrubbed(source, "full-text-c1-item.txt")
        assertEquals(exports(), copy.parentFile)
        val out = copy.readText()
        for (s in secrets) assertFalse(s in out, "$s left in: $out")
        assertEquals(text, source.readText(), "the kept full text is left as it was")
    }

    @Test
    fun `each new copy clears those older than an hour`() = runTest {
        val old = leave("old.md").apply { setLastModified(now - ShareCopies.MAX_AGE_MS - 1) }
        val fresh = leave("fresh.md").apply { setLastModified(now - 1_000) }
        copies().dir()
        assertFalse(old.exists())
        assertTrue(fresh.exists())
    }

    @Test
    fun `starting empties the folder`() = runTest {
        val graph = TestGraph(backgroundScope)
        val lock = AppLock.forTest(graph.settingsRepository, { true }, backgroundScope) { now }
        leave("a.md")
        leave("b.pdf")
        copies().start(lock, backgroundScope)
        runCurrent()
        assertTrue(exports().listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `the folder is emptied when Locus locks, not while it stays open`() = runTest {
        val graph = TestGraph(backgroundScope)
        var lockNow = 0L
        val lock = AppLock.forTest(graph.settingsRepository, { true }, backgroundScope) { lockNow }
        lock.setEnabled(true)
        lock.setLockAfter(1)
        runCurrent()
        copies().let { c -> backgroundScope.launchFollow(c, lock) }
        runCurrent()
        val shared = leave("chat.md")
        // A short trip away: still open, the copy stays for the app it was shared to.
        lockNow = 1_000; lock.onBackground()
        lockNow = 2_000; lock.onForeground()
        runCurrent()
        assertTrue(shared.exists())
        // Away longer than "Lock after": Locus locks, and the copy goes.
        lockNow = 3_000; lock.onBackground()
        lockNow = 3_000 + 2 * 60_000; lock.onForeground()
        runCurrent()
        assertFalse(shared.exists())
    }

    @Test
    fun `with the lock off, going away and back clears nothing`() = runTest {
        val graph = TestGraph(backgroundScope)
        var lockNow = 0L
        val lock = AppLock.forTest(graph.settingsRepository, { true }, backgroundScope) { lockNow }
        runCurrent()
        copies().let { c -> backgroundScope.launchFollow(c, lock) }
        runCurrent()
        val shared = leave("chat.md")
        lockNow = 1_000; lock.onBackground()
        lockNow = 1_000 + 60 * 60_000; lock.onForeground()
        runCurrent()
        assertTrue(shared.exists())
    }

    @Test
    fun `deleting a chat empties the folder, and so does run-chat retention`() = runTest {
        val graph = TestGraph(backgroundScope)
        val deleter = ChatDeleter(graph.conversations, graph.runner, browser = null, drafts = null, external = null, appLock = null, shareCopies = copies())
        val chat = graph.conversations.create(null)
        leave("chat.md")
        deleter.delete(chat.id, external = false)
        runCurrent()
        assertTrue(exports().listFiles().orEmpty().isEmpty())

        val run = graph.conversations.create(null)
        graph.database.conversationDao.get(run.id)?.let { graph.database.conversationDao.upsert(it.copy(runOfTaskId = "t1")) }
        leave("run.md")
        assertEquals(listOf(run.id), deleter.deleteRunChats("t1", listOf(run.id)))
        runCurrent()
        assertTrue(exports().listFiles().orEmpty().isEmpty())
    }

    private fun kotlinx.coroutines.CoroutineScope.launchFollow(copies: ShareCopies, lock: AppLock) =
        launch { copies.followLock(lock.status) }
}
