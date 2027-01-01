package dev.locus.core.data.remote

import dev.locus.core.data.ReadRace
import dev.locus.core.remote.PulledChange
import dev.locus.core.remote.RemoteEntry
import dev.locus.core.remote.RemoteFs
import dev.locus.core.remote.RemoteStat
import dev.locus.core.remote.RemoteSync
import dev.locus.core.remote.SyncRules
import dev.locus.core.remote.SyncState
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A folder of the project swapped for a link while [RemoteSync] reads a file in it ([ReadRace]): nothing outside the
 * project is read or sent. The rest of RemoteSync's tests are in core/remote; these need this module's [ReadRace].
 */
class RemoteSyncSwapTest {
    @get:Rule val tmp = TemporaryFolder()

    private val project by lazy { tmp.newFolder("workspace", "app") }
    private val outside by lazy { tmp.newFolder("outside") }
    private val tmpParent by lazy { tmp.newFolder("cache", "remote-sync") }

    /** A machine's folder in memory. */
    private class FakeFs : RemoteFs {
        /** Directory path to its entries. */
        val dirs = linkedMapOf<String, MutableList<RemoteEntry>>()
        val content = mutableMapOf<String, ByteArray>()
        val uploads = mutableListOf<String>()

        fun file(dir: String, name: String, text: String) {
            dirs.getValue(dir) += RemoteEntry(name, RemoteEntry.Kind.FILE, RemoteStat(text.length.toLong(), 1, false))
            content["$dir/$name"] = text.toByteArray()
        }

        fun dir(parent: String, name: String) {
            dirs.getValue(parent) += RemoteEntry(name, RemoteEntry.Kind.DIR, RemoteStat(0, 0, false))
            dirs["$parent/$name"] = mutableListOf()
        }

        override suspend fun list(dir: String) = dirs[dir]?.toList()
        override suspend fun stat(path: String) = content[path]?.let { RemoteStat(it.size.toLong(), 1, false) }
        override suspend fun upload(path: String, source: () -> InputStream, executable: Boolean): RemoteStat {
            val bytes = source().use { it.readBytes() }
            uploads += path
            content[path] = bytes
            return RemoteStat(bytes.size.toLong(), 1, executable)
        }
        override suspend fun download(path: String, sink: OutputStream, maxBytes: Long): Long {
            val bytes = content.getValue(path)
            sink.write(bytes)
            return bytes.size.toLong()
        }
        override suspend fun readFrom(path: String, offset: Long, maxBytes: Int) = ByteArray(0)
        override suspend fun mkdirs(path: String) = Unit
        override suspend fun remove(path: String) {
            content.remove(path)
        }
    }

    private fun sync(fs: RemoteFs) = RemoteSync(fs, project, REMOTE, SyncRules(null), emptyList(), tmpParent, anchor = project.parentFile)

    /** Applies changes the way RemoteExecution does, minus the trash: write the download over the file, or delete it. */
    private val apply = { _: String, target: File, downloaded: File?, _: PulledChange.Kind ->
        if (downloaded == null) {
            target.delete()
        } else {
            target.parentFile?.mkdirs()
            downloaded.copyTo(target, overwrite = true)
        }
        Unit
    }

    @Test
    fun `sync up never uploads through a folder swapped for a link at the open, and goes on with the rest`() = runBlocking {
        val src = File(project, "src").apply { mkdirs() }
        File(src, "main.py").writeText("print(1)")
        File(project, "README.md").writeText("readme")
        File(outside, "main.py").writeText("PRIVATE KEY")
        val fs = FakeFs()
        val s = sync(fs)
        val scan = s.scanLocal()
        val (state, report) = ReadRace().use { race ->
            // The first file read is hashed through src/ while it's swapped for a link to elsewhere.
            race.arm(src, outside)
            s.up(SyncState(), scan).also { assertTrue(race.raced) }
        }
        assertEquals(listOf("src/main.py"), report.refused)
        assertEquals(listOf("src/main.py"), report.swapped)
        assertEquals(listOf("$REMOTE/README.md"), fs.uploads)
        assertEquals(setOf("README.md"), state.files.keys)
        assertTrue(fs.content.values.none { String(it).contains("PRIVATE KEY") })
        // Without a race it goes as before.
        s.up(state, s.scanLocal())
        assertEquals("print(1)", String(fs.content.getValue("$REMOTE/src/main.py")))
    }

    @Test
    fun `sync down never hashes the phone's copy through a swapped folder, and leaves it`() = runBlocking {
        val src = File(project, "src").apply { mkdirs() }
        val mine = File(src, "main.py").apply { writeText("print(1)") }
        File(outside, "main.py").writeText("PRIVATE KEY")
        val fs = FakeFs()
        fs.dirs[REMOTE] = mutableListOf()
        fs.dir(REMOTE, "src")
        fs.file("$REMOTE/src", "main.py", "print(2)")
        fs.file(REMOTE, "other.txt", "fine")
        val (_, report) = ReadRace().use { race ->
            race.arm(src, outside)
            sync(fs).down(SyncState(), apply).also { assertTrue(race.raced) }
        }
        assertEquals(listOf("src/main.py"), report.refused)
        assertEquals(listOf("src/main.py"), report.swapped)
        assertEquals("print(1)", mine.readText())
        assertEquals("PRIVATE KEY", File(outside, "main.py").readText())
        assertEquals(listOf("other.txt"), report.pulled.map { it.path })
    }

    private companion object {
        const val REMOTE = "/home/me/locus/app"
    }
}
