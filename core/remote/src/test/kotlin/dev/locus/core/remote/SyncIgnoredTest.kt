package dev.locus.core.data.remote

import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A file the scans leave out isn't deleted (#808): a path `.locusignore` now skips, by name or by folder, keeps its
 * entry and its copy on both sides.
 */
class SyncIgnoredTest {
    @get:Rule val tmp = TemporaryFolder()

    private val workspace by lazy { tmp.newFolder("workspace") }
    private val project by lazy { File(workspace, "app").apply { mkdirs() } }
    private val machine = MemorySftp().apply { dirs += listOf("/home", "/home/u", ROOT) }
    private val trashed = mutableListOf<String>()

    private fun sync(ignore: String?) = RemoteSync(SftpFs(machine), project, ROOT, SyncRules(ignore), emptyList(), tmp.newFolder(), workspace)

    private val apply = { _: String, target: File, downloaded: File?, _: PulledChange.Kind ->
        if (target.isFile) trashed += target.readText()
        if (downloaded == null) target.delete() else downloaded.copyTo(target, overwrite = true)
        Unit
    }

    /** data/raw.txt and notes.log synced to both sides. */
    private fun synced(): SyncState {
        machine.files.clear()
        project.deleteRecursively()
        File(project, "data").mkdirs()
        File(project, "data/raw.txt").writeText("raw")
        File(project, "notes.log").writeText("log")
        return runBlocking { sync(null).up(SyncState()).first }
    }

    @Test
    fun `a newly ignored file or folder is deleted on neither side`() {
        for (ignore in listOf("data/", "*.log", "/data/raw.txt")) {
            trashed.clear()
            val state = synced()
            val (afterUp, up) = runBlocking { sync(ignore).up(state) }
            val (afterDown, _) = runBlocking { sync(ignore).down(afterUp, apply) }
            assertEquals(0, up.removedRemote, ignore)
            assertEquals("raw", machine.text("$ROOT/data/raw.txt"), ignore)
            assertEquals("log", machine.text("$ROOT/notes.log"), ignore)
            assertTrue(File(project, "data/raw.txt").isFile && File(project, "notes.log").isFile, ignore)
            assertEquals(emptyList(), trashed, ignore)
            assertEquals(state.files.keys, afterDown.files.keys, "$ignore: the entries stay")
        }
    }

    @Test
    fun `skipsAny looks at every folder on the way`() {
        val rules = SyncRules("data/\n")
        assertTrue(rules.skipsAny("data/raw.txt"))
        assertTrue(rules.skipsAny("data/deep/raw.txt"))
        assertTrue(rules.skipsAny("src/node_modules/x/index.js"))
        assertTrue(!rules.skipsAny("src/data.txt"))
    }

    private companion object {
        const val ROOT = "/home/u/app"
    }
}
