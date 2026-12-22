package dev.locus.core.data.remote

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.connectbot.sshlib.SftpClient
import org.connectbot.sshlib.SftpResult
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** [SftpFs.recover] and [SftpFs.upload] with an [Expected] (#808), on an SFTP v3 server in memory ([MemorySftp]). */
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
        SftpFs(sftp).recover(path)
        assertEquals(mapOf(path to "old"), sftp.files.mapValues { String(it.value.bytes) })
    }

    @Test
    fun `recover leaves a backup next to a file at the path`() = runBlocking {
        sftp.put(path, "new")
        sftp.put(old, "old")
        sftp.put(part, "half")
        SftpFs(sftp).recover(path)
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
}
