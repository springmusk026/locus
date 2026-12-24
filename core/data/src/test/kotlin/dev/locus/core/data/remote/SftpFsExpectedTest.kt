package dev.locus.core.data.remote

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import dev.locus.core.agent.ToolException
import org.connectbot.sshlib.SftpAttributes
import org.connectbot.sshlib.SftpClient
import org.connectbot.sshlib.SftpResult
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * [SftpFs.recover] and [SftpFs.upload] with an [Expected] (#808, #830), and the folder operations a sync needs (#831),
 * on an SFTP v3 server in memory ([MemorySftp]).
 */
class SftpFsExpectedTest {
    private val path = "/srv/app/main.py"
    private val part = "/srv/app/.locus-part-main.py"
    private val old = "/srv/app/.locus-old-main.py"
    private val sftp = MemorySftp().apply { dirs += listOf("/srv", "/srv/app") }

    private fun upload(expected: Expected, client: SftpClient = sftp, text: String = "new") =
        runBlocking { SftpFs(client).upload(path, { text.byteInputStream() }, false, expected) }

    private fun expectedNow() = runBlocking { SftpFs(sftp).stat(path)!!.let { Expected.Stat(it.size, it.mtime) } }

    @Test
    fun `recover puts back a file a replace moved aside, and removes the part`() = runBlocking {
        sftp.put(old, "old")
        sftp.put(part, "half")
        SftpFs(sftp).recover(path, sftp.files.getValue(old).let { Expected.Stat(it.bytes.size.toLong(), it.mtime.toLong()) }, hash("old"))
        assertEquals(mapOf(path to "old"), sftp.files.mapValues { String(it.value.bytes) })
    }

    @Test
    fun `recover leaves a backup next to a file at the path`() = runBlocking {
        sftp.put(path, "new")
        sftp.put(old, "old")
        sftp.put(part, "half")
        SftpFs(sftp).recover(path, sftp.files.getValue(old).let { Expected.Stat(it.bytes.size.toLong(), it.mtime.toLong()) }, hash("old"))
        assertEquals(mapOf(path to "new", old to "old"), sftp.files.mapValues { String(it.value.bytes) })
    }

    @Test
    fun `expecting nothing, a file that is there is never replaced`() {
        sftp.put(path, "theirs")
        assertFailsWith<RemoteChangedException> { upload(Expected.Nothing) }
        assertEquals(mapOf(path to "theirs"), sftp.files.mapValues { String(it.value.bytes) })
    }

    @Test
    fun `expecting a file, only that one is replaced`() {
        sftp.put(path, "old")
        val expected = expectedNow()
        sftp.put(path, "changed there")
        assertFailsWith<RemoteChangedException> { upload(expected) }
        assertEquals(mapOf(path to "changed there"), sftp.files.mapValues { String(it.value.bytes) })

        upload(expectedNow())
        assertEquals(mapOf(path to "new"), sftp.files.mapValues { String(it.value.bytes) })
    }

    @Test
    fun `a leftover backup that isn't the expected file is moved aside, never deleted`() {
        sftp.put(old, "only copy of something")
        sftp.put(path, "old")
        upload(expectedNow())
        assertEquals(
            mapOf(path to "new", "/srv/app/.locus-old-1-main.py" to "only copy of something"),
            sftp.files.mapValues { String(it.value.bytes) },
        )
        val listed = runBlocking { RemoteSync(SftpFs(sftp), kotlin.io.path.createTempDirectory().toFile(), "/srv/app", SyncRules(null), emptyList(), kotlin.io.path.createTempDirectory().toFile(), java.io.File("/")).scanRemote() }
        assertEquals(setOf("main.py"), listed.files!!.keys, "the sync skips it")
    }

    @Test
    fun `a cancel between the renames doesn't split them`() = runBlocking {
        sftp.put(path, "old")
        val expected = expectedNow()
        val job = launch(start = CoroutineStart.LAZY) { runCatching { SftpFs(sftp).upload(path, { "new".byteInputStream() }, false, expected) } }
        sftp.job = job
        // The plain rename of the part is refused; then lstat of the backup name; then the move aside, cancelled after.
        sftp.hooks["rename:$part"] = { sftp.trap = MemorySftp.Trap(sftp.ops + 1, MemorySftp.When.AFTER, MemorySftp.Mode.CANCEL) }
        job.join()
        assertTrue(job.isCancelled, "the cancel landed")
        assertEquals(mapOf(path to "new"), sftp.files.mapValues { String(it.value.bytes) })
    }

    @Test
    fun `renames on a dead connection give up after the timeout, leaving the old file`() = runBlocking {
        sftp.put(path, "old")
        val hanging = object : SftpClient by sftp {
            override suspend fun rename(oldPath: String, newPath: String): SftpResult<Unit> {
                if (oldPath == path) delay(60_000)
                return sftp.rename(oldPath, newPath)
            }
        }
        assertFailsWith<java.io.IOException> { SftpFs(hanging, renameTimeoutMs = 200).upload(path, { "new".byteInputStream() }, false, expectedNow()) }
        assertEquals("old", sftp.text(path))
    }

    @Test
    fun `the stat returned is the part's, not of a file put there right after`() {
        val racing = object : SftpClient by sftp {
            override suspend fun rename(oldPath: String, newPath: String): SftpResult<Unit> =
                sftp.rename(oldPath, newPath).also { if (newPath == path && it is SftpResult.Success) sftp.put(path, "someone else's, longer") }
        }
        val stat = upload(Expected.Nothing, racing)
        assertEquals(3, stat.size)
        assertNotEquals(runBlocking { SftpFs(sftp).stat(path) }, stat)
    }

    private fun files() = sftp.files.mapValues { String(it.value.bytes) }

    private fun hash(text: String) = RemoteSync.sha256(text.byteInputStream())

    @Test
    fun `recover puts back only the file the upload replaced`() = runBlocking {
        sftp.put(old, "old")
        sftp.put(part, "half")
        val stamps = SftpFs(sftp).stat(old)!!
        SftpFs(sftp).recover(path, Expected.Stat(stamps.size, stamps.mtime), hash("old"))
        assertEquals(mapOf(path to "old"), files())
    }

    @Test
    fun `recover puts back a file edited on the machine right before it was moved aside`() = runBlocking {
        sftp.put(old, "edited there")
        val stamps = SftpFs(sftp).stat(old)!!
        SftpFs(sftp).recover(path, Expected.Stat(stamps.size, stamps.mtime - 1), hash("what was agreed"))
        assertEquals(mapOf(path to "edited there"), files())
    }

    @Test
    fun `recover moves aside a backup that isn't what the upload replaced, and never restores one when nothing was expected`() = runBlocking {
        sftp.put(old, "older, from another failure")
        val stamps = SftpFs(sftp).stat(old)!!
        // Other stamps, other content, or nothing expected at all: kept under a free name, never put at the path.
        SftpFs(sftp).recover(path, Expected.Stat(stamps.size, stamps.mtime + 1), hash("older, from another failure"))
        sftp.put(old, "older, from another failure")
        SftpFs(sftp).recover(path, Expected.Stat(stamps.size, sftp.files.getValue(old).mtime.toLong()), hash("something else"))
        sftp.put(old, "older, from another failure")
        SftpFs(sftp).recover(path, Expected.Nothing, hash("older, from another failure"))
        val aside = (1..3).map { "/srv/app/.locus-old-$it-main.py" }
        assertEquals(aside.associateWith { "older, from another failure" }, files())
    }

    @Test
    fun `an upload to the same path in the middle of a sync's never mixes with it`() {
        sftp.put(path, "old")
        val expected = expectedNow()
        val other = { runBlocking { SftpFs(sftp).upload(path, { "from sftp_upload".byteInputStream() }, false) } }
        // The sync's part file is open when the other upload runs from start to end.
        val during = { other(); "from the sync".byteInputStream() }
        assertFailsWith<RemoteChangedException> { runBlocking { SftpFs(sftp).upload(path, during, false, expected) } }
        assertEquals(mapOf(path to "from sftp_upload"), files())
    }

    @Test
    fun `a new file is dated a moment back, so an edit right after it always shows, and a replaced one isn't`() {
        sftp.frozen = true
        val new = upload(Expected.Nothing)
        assertEquals(sftp.clock - SftpFs.BACK_S, new.mtime)
        assertEquals(new.mtime, runBlocking { SftpFs(sftp).stat(path)!!.mtime })
        assertEquals(false, new.recent)
        val replaced = upload(expectedNow())
        assertEquals(sftp.clock.toLong(), replaced.mtime)
        assertEquals(true, replaced.recent)
    }

    @Test
    fun `a machine that won't take a time still gets the file, whose time is then not trusted`() {
        val stubborn = object : SftpClient by sftp {
            override suspend fun setstat(path: String, attrs: SftpAttributes): SftpResult<Unit> =
                if (attrs.mtime != null) SftpResult.ServerError(org.connectbot.sshlib.SftpStatusCode.PERMISSION_DENIED, "no") else sftp.setstat(path, attrs)
        }
        assertEquals(true, upload(Expected.Nothing, stubborn).recent)
        assertEquals("new", sftp.text(path))
    }

    @Test
    fun `a remove takes only the expected file, and leaves an older leftover and no gap`() = runBlocking {
        val fs = SftpFs(sftp)
        sftp.put(old, "only copy of something")
        sftp.put(path, "agreed")
        val expected = expectedNow()
        sftp.put(path, "edited there")
        assertEquals(false, fs.remove(path, expected))
        assertEquals("edited there", sftp.text(path))
        assertEquals(true, fs.remove(path, expectedNow()))
        assertEquals(true, fs.remove(path, expected), "gone already")
        assertEquals(mapOf("/srv/app/.locus-old-1-main.py" to "only copy of something"), files())
    }

    @Test
    fun `the clock is the machine's own, and asking leaves nothing behind`() = runBlocking {
        sftp.clock = 50
        assertEquals(51, SftpFs(sftp).clock("/srv/app"))
        assertEquals(null, SftpFs(sftp).clock("/srv/none"))
        assertEquals(emptyMap(), files())
    }

    @Test
    fun `a folder is made where nothing is, refused under a file, and found through a link`() = runBlocking {
        val fs = SftpFs(sftp)
        fs.mkdirs("/srv/app/src/main")
        assertTrue("/srv/app/src/main" in sftp.dirs)
        sftp.put("/srv/app/conf", "a file")
        assertEquals("/srv/app/conf", assertFailsWith<FileInTheWayException> { fs.mkdirs("/srv/app/conf") }.path)
        assertEquals("/srv/app/conf", assertFailsWith<FileInTheWayException> { fs.mkdirs("/srv/app/conf/deeper/still") }.path)
        assertTrue(sftp.dirs.none { it.startsWith("/srv/app/conf") })
        val linked = object : SftpClient by sftp {
            override suspend fun lstat(path: String) =
                if (path == "/srv/link") SftpResult.Success(SftpAttributes(0, null, null, 0xA1FF, null, 0)) else sftp.lstat(path)

            override suspend fun stat(path: String) =
                if (path == "/srv/link") SftpResult.Success(SftpAttributes(0, null, null, 0x41ED, null, 0)) else sftp.stat(path)
        }
        SftpFs(linked).mkdirs("/srv/link")
    }

    @Test
    fun `a folder is removed only when empty, and a rename moves a folder but never onto a name that exists`() = runBlocking {
        val fs = SftpFs(sftp)
        sftp.put("/srv/app/lib/x.kt", "X")
        assertEquals(false, fs.removeFolder("/srv/app/lib"))
        sftp.files.remove("/srv/app/lib/x.kt")
        assertEquals(true, fs.removeFolder("/srv/app/lib"))
        assertTrue("/srv/app/lib" !in sftp.dirs)
        sftp.put("/srv/app/Src/a.kt", "A")
        fs.rename("/srv/app/Src", "/srv/app/src")
        assertEquals(mapOf("/srv/app/src/a.kt" to "A"), files())
        sftp.ignoreCase = true
        assertFailsWith<ToolException> { fs.rename("/srv/app/src", "/srv/app/SRC") }
        assertFailsWith<ToolException> { fs.rename("/srv/app/src/a.kt", "/srv/app/src/A.kt") }
        assertEquals(mapOf("/srv/app/src/a.kt" to "A"), files())
        assertEquals("A", sftp.text("/srv/app/SRC/A.KT"), "found whatever the case")
    }
}
