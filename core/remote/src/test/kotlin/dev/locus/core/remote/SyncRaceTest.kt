package dev.locus.core.data.remote

import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InputStream
import java.io.OutputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Two narrow cases of #808 the interruption matrix can't aim at: a machine file changed between up's two looks before
 * a delete, and an upload intent settled when the machine's stamps can't tell Locus's file from the known one.
 */
class SyncRaceTest {
    @get:Rule val tmp = TemporaryFolder()

    /** A machine whose files have the stamps a test gives them; [onStat] runs after each stat with its count for the path. */
    private class StampFs : RemoteFs {
        val files = mutableMapOf<String, Pair<String, Long>>()
        val removed = mutableListOf<String>()
        private val stats = mutableMapOf<String, Int>()
        var onStat: (path: String, n: Int) -> Unit = { _, _ -> }

        override suspend fun list(dir: String) = files.filterKeys { it.substringBeforeLast('/') == dir }
            .map { (p, f) -> RemoteEntry(p.substringAfterLast('/'), RemoteEntry.Kind.FILE, RemoteStat(f.first.length.toLong(), f.second, false)) }

        override suspend fun stat(path: String): RemoteStat? {
            val now = files[path]?.let { RemoteStat(it.first.length.toLong(), it.second, false) }
            onStat(path, stats.merge(path, 1, Int::plus)!!)
            return now
        }

        override suspend fun upload(path: String, source: () -> InputStream, executable: Boolean): RemoteStat {
            files[path] = source().use { String(it.readBytes()) } to 500
            return stat(path)!!
        }

        override suspend fun download(path: String, sink: OutputStream, maxBytes: Long): Long {
            val bytes = files.getValue(path).first.toByteArray()
            sink.write(bytes)
            return bytes.size.toLong()
        }

        override suspend fun readFrom(path: String, offset: Long, maxBytes: Int) = ByteArray(0)
        override suspend fun mkdirs(path: String) = Unit
        override suspend fun remove(path: String) {
            removed += path
            files.remove(path)
        }
    }

    private val fs = StampFs()
    private val workspace by lazy { tmp.newFolder("workspace") }
    private val project by lazy { java.io.File(workspace, "app").apply { mkdirs() } }

    private fun sync() = RemoteSync(fs, project, ROOT, SyncRules(null), emptyList(), tmp.newFolder(), workspace)

    private fun hash(text: String) = RemoteSync.sha256(text.byteInputStream())

    /** g.txt, agreed as "G1" at machine mtime 100, then deleted on the phone. */
    private val deleted = SyncState(files = mapOf("g.txt" to SyncState.Synced(hash("G1"), 2, 1, 2, 100)))

    @Test
    fun `a file deleted on the phone is deleted on the machine when it is still the agreed one`() = runBlocking {
        fs.files["$ROOT/g.txt"] = "G1" to 100
        val (state, report) = sync().up(deleted)
        assertEquals(listOf("$ROOT/g.txt"), fs.removed)
        assertEquals(1, report.removedRemote)
        assertTrue(state.files.isEmpty())
    }

    @Test
    fun `a file changed on the machine between the first look and the delete stays, and so does its entry`() = runBlocking {
        fs.files["$ROOT/g.txt"] = "G1" to 100
        fs.onStat = { path, n -> if (path == "$ROOT/g.txt" && n == 1) fs.files[path] = "G2 on the machine" to 101 }
        val (state, report) = sync().up(deleted)
        assertEquals(emptyList(), fs.removed)
        assertEquals(0, report.removedRemote)
        assertEquals("G2 on the machine", fs.files.getValue("$ROOT/g.txt").first)
        assertEquals(deleted.files, state.files)
        assertTrue(state.pending.isEmpty())
    }

    /** a.txt agreed as "A1" (2 bytes) at machine mtime 100; an upload of "A2" (also 2 bytes) was pending when cut off. */
    private val pending = SyncState(
        files = mapOf("a.txt" to SyncState.Synced(hash("A1"), 2, 1, 2, 100)),
        pending = mapOf("a.txt" to SyncState.Pending(SyncState.Pending.Kind.UPLOAD, hash("A2"), 2, 7)),
    )

    @Test
    fun `an upload placed in the same second with the same size is agreed, by its hash`() = runBlocking {
        fs.files["$ROOT/a.txt"] = "A2" to 100
        val settled = sync().settle(pending)
        assertEquals(SyncState.Synced(hash("A2"), 2, 7, 2, 100, unsure = true), settled.files["a.txt"])
        assertTrue(settled.pending.isEmpty())
    }

    @Test
    fun `the known file at the same stamps stays known, and the intent goes`() = runBlocking {
        fs.files["$ROOT/a.txt"] = "A1" to 100
        val settled = sync().settle(pending)
        assertEquals(pending.files, settled.files)
        assertTrue(settled.pending.isEmpty())
    }

    private companion object {
        const val ROOT = "/home/u/app"
    }
}
