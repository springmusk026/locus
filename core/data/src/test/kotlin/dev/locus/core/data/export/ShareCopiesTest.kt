package dev.locus.core.data.export

import kotlin.test.assertFailsWith
import dev.locus.core.testing.TestVault
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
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

    private fun TestScope.copies(vault: suspend () -> Collection<String> = { listOf(vaultValue) }, later: CoroutineScope? = null) =
        ShareCopies({ temp.root }, vault, { now }, StandardTestDispatcher(testScheduler), later)

    private fun exports() = File(temp.root, ShareCopies.DIR)

    private fun leave(name: String): File = File(exports().apply { mkdirs() }, name).apply { writeText("x") }

    // Built from pieces so a secret scanner doesn't flag the test file.
    private val awsSecret = "wJalrXUtnFEMI/K7MDENG/" + "bPxRfiCYFAKEFAKEKEY"
    private val secrets = listOf(awsSecret, "hunter2hunter2", "s3cr3t-db-pass", vaultValue)
    private val text = "aws_secret_access_key = $awsSecret\n{\"secretAccessKey\":\"$awsSecret\"}\n" +
        "password=hunter2hunter2\nDB_PASSWORD=s3cr3t-db-pass\nthe vault holds $vaultValue\n"

    @Test
    fun `the scrubber takes the vault's values and every pattern, as redacted`() = runTest {
        val out = copies().forSharing().also { assertTrue(it.keysRead) }.scrubber.scrub(text)
        for (s in secrets) assertFalse(s in out, "$s left in: $out")
        assertTrue("DB_PASSWORD=[redacted]" in out && "the vault holds [redacted]" in out, out)
        assertFalse("[secret]" in out, out)
    }

    @Test
    fun `a vault that can't be read still leaves the patterns`() = runTest {
        val scrub = copies(vault = { error("locked") }).forSharing()
        val out = scrub.scrubber.scrub(text)
        assertFalse("hunter2hunter2" in out || awsSecret in out, out)
        assertFalse(scrub.keysRead, "and the share can say so")
        val source = temp.newFile("item.txt").apply { writeText(text) }
        val copy = copies(vault = { error("locked") }).copyScrubbed(source, "full-text-c1-item.txt")
        assertFalse(copy.keysRead || awsSecret in copy.file.readText())
    }

    @Test
    fun `the app's own copies tell a closed vault from one without keys`() = runTest {
        val vault = TestVault(open = false)
        val g = TestGraph(backgroundScope, vault = vault)
        val copies = ShareCopies(g.context, { g.secrets }, backgroundScope)
        assertFalse(copies.forSharing().keysRead)
        vault.setOpen(true)
        assertTrue(copies.forSharing().keysRead)
    }

    @Test
    fun `a share stopped while the vault is read is stopped`() = runTest {
        assertFailsWith<kotlinx.coroutines.CancellationException> { copies(vault = { throw kotlinx.coroutines.CancellationException("closed") }).forSharing() }
    }

    @Test
    fun `the full-text copy is scrubbed and lands in exports`() = runTest {
        val source = temp.newFile("item.txt").apply { writeText(text) }
        val copy = copies().copyScrubbed(source, "full-text-c1-item.txt").also { assertTrue(it.keysRead) }.file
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

    private val old get() = now - ShareCopies.MAX_AGE_MS - 1
    private val pastGrace get() = now - ShareCopies.READ_GRACE_MS - 1
    private val fresh get() = now - 1_000

    /** A copy in [chat]'s folder (the root when null), last modified at [at]. */
    private fun leaveIn(chat: String?, name: String, at: Long): File {
        val dir = if (chat == null) exports().apply { mkdirs() } else File(exports(), chat).apply { mkdirs() }
        val file = File(dir, name).apply { writeText("x"); setLastModified(at) }
        // A folder's time is its newest entry's, as on a phone where it changes when a copy is written into it.
        if (chat != null) dir.setLastModified(dir.listFiles().orEmpty().maxOf { it.lastModified() })
        return file
    }

    @Test
    fun `a chat's folder just made for a copy isn't swept before the copy is written`() = runTest {
        val folder = copies().dir("chatA").apply { setLastModified(fresh) }
        leaveIn(null, "old.md", old)
        copies().sweep()
        assertTrue(folder.exists())
        assertFalse(File(exports(), "old.md").exists())
    }

    @Test
    fun `starting keeps a fresh copy and removes an hour-old one, in a subfolder too`() = runTest {
        val graph = TestGraph(backgroundScope)
        val lock = AppLock.forTest(graph.settingsRepository, { true }, backgroundScope) { now }
        val freshRoot = leaveIn(null, "a.md", fresh)
        val oldRoot = leaveIn(null, "b.pdf", old)
        val freshChat = leaveIn("c1", "c.md", fresh)
        val oldChat = leaveIn("c2", "d.md", old)
        copies().start(lock, backgroundScope)
        runCurrent()
        assertTrue(freshRoot.exists() && freshChat.exists())
        assertFalse(oldRoot.exists())
        assertFalse(oldChat.exists())
        assertFalse(oldChat.parentFile.exists(), "the emptied subfolder goes")
    }

    @Test
    fun `the age sweep walks subfolders and leaves the ones still holding a copy`() = runTest {
        val gone = leaveIn("c1", "old.md", old)
        val kept = leaveIn("c2", "fresh.md", fresh)
        leaveIn("c2", "old.md", old)
        copies().sweep()
        assertFalse(gone.exists() || gone.parentFile.exists())
        assertTrue(kept.exists())
        assertFalse(File(kept.parentFile, "old.md").exists())
    }

    @Test
    fun `a chat's copy goes in its folder named by the sanitised id, the root without one`() = runTest {
        val c = copies()
        assertEquals(File(exports(), "a_b-C_9"), c.dir("a/b-C.9"))
        assertEquals(exports(), c.dir())
        assertEquals(exports(), c.dir(null))
    }

    @Test
    fun `forgetting a chat keeps another chat's and the root's fresh copies`() = runTest {
        val a = leaveIn("chatA", "a.md", fresh)
        val aOld = leaveIn("chatA", "a-old.md", pastGrace)
        val root = leaveIn(null, "root.md", pastGrace)
        leaveIn("chatB", "b.md", pastGrace)
        copies().forget(listOf("chatB"))
        assertTrue(a.exists() && aOld.exists() && root.exists())
        assertFalse(File(exports(), "chatB").exists())
    }

    @Test
    fun `forgetting a chat removes its copies past the grace and keeps its fresh one`() = runTest {
        val past = leaveIn("chatB", "past.md", pastGrace)
        val young = leaveIn("chatB", "young.md", now - ShareCopies.READ_GRACE_MS + 1_000)
        copies().forget(listOf("chatB"))
        assertFalse(past.exists())
        assertTrue(young.exists())
    }

    @Test
    fun `a deleted chat's young copy goes once it's past the grace, and another chat's stays`() = runTest {
        val later = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val young = leaveIn("chatB", "chat.pdf", now - 30_000)
        val other = leaveIn("chatA", "other.pdf", now - 30_000)
        copies(later = later).forget(listOf("chatB"))
        assertTrue(young.exists(), "another app may still be reading it")
        // Just before the grace (plus the margin) is up for it, measured from when it was written: still there.
        val wait = ShareCopies.READ_GRACE_MS - 30_000 + ShareCopies.FOLLOW_UP_MARGIN_MS
        now += wait - 1
        advanceTimeBy(wait - 1)
        runCurrent()
        assertTrue(young.exists())
        now += 2
        advanceTimeBy(2)
        runCurrent()
        assertFalse(young.exists() || young.parentFile.exists(), "gone soon after the grace, with its folder")
        assertTrue(other.exists(), "another chat's copy stays")
        assertTrue(later.coroutineContext.job.children.none(), "one pass, not a loop")
    }

    @Test
    fun `forgetting a chat with no young copy schedules nothing`() = runTest {
        val later = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        leaveIn("chatB", "past.md", pastGrace)
        copies(later = later).forget(listOf("chatB"))
        assertTrue(later.coroutineContext.job.children.none())
    }

    @Test
    fun `forgetting also runs the hour's sweep`() = runTest {
        val oldElsewhere = leaveIn("chatA", "old.md", old)
        copies().forget(listOf("chatB"))
        assertFalse(oldElsewhere.exists())
    }

    @Test
    fun `locking empties every folder, fresh copies and subfolders included`() = runTest {
        val a = leaveIn("chatA", "a.md", fresh)
        val root = leaveIn(null, "root.md", fresh)
        copies().clear()
        assertFalse(a.exists() || root.exists())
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
    fun `deleting a chat clears its older copies, and so does run-chat retention, and neither touches other chats`() = runTest {
        val graph = TestGraph(backgroundScope)
        val deleter = ChatDeleter(graph.conversations, graph.runner, browser = null, drafts = null, external = null, appLock = null, shareCopies = copies())
        val other = leaveIn("other-chat", "other.md", fresh)
        val rootCopy = leaveIn(null, "root.md", fresh)
        val chat = graph.conversations.create(null)
        val mine = leaveIn(chat.id, "chat.md", pastGrace)
        val young = leaveIn(chat.id, "young.md", fresh)
        deleter.delete(chat.id, external = false)
        runCurrent()
        assertFalse(mine.exists())
        assertTrue(young.exists() && other.exists() && rootCopy.exists())

        val run = graph.conversations.create(null)
        graph.database.conversationDao.get(run.id)?.let { graph.database.conversationDao.upsert(it.copy(runOfTaskId = "t1")) }
        val runCopy = leaveIn(run.id, "run.md", pastGrace)
        assertEquals(listOf(run.id), deleter.deleteRunChats("t1", listOf(run.id)))
        runCurrent()
        assertFalse(runCopy.exists())
        assertTrue(other.exists() && rootCopy.exists())
    }

    private fun kotlinx.coroutines.CoroutineScope.launchFollow(copies: ShareCopies, lock: AppLock) =
        launch { copies.followLock(lock.status) }
}
