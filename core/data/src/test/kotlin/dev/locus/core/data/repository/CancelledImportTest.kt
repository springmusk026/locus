package dev.locus.core.data.repository

import android.net.Uri
import dev.locus.core.agent.tools.Workspace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** An attachment the user cancels while it's copied in ([CancellableCopy]), also when its provider hangs. */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36])
class CancelledImportTest {
    /** A read of a file in the cloud: some of it, then nothing until [resume]. */
    private class Stalled : java.io.InputStream() {
        val waiting = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        private var given = false

        override fun read(): Int = error("read in blocks")

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (!given) return 4.also { given = true }
            waiting.countDown()
            resume.await()
            return -1
        }
    }

    @Test
    fun `a cancelled import leaves nothing, at once and when its read ends late`() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        val root = Files.createTempDirectory("import").toFile()
        val repo = WorkspaceRepository(context, Workspace(File(root, "workspace").apply { mkdirs() }, File(root, "trash")), Dispatchers.IO)
        val inbox = File(root, "workspace/inbox")
        suspend fun until(what: String, check: () -> Boolean) = withTimeout(10_000) { while (!check()) delay(5) }.also { assertTrue(check(), what) }
        val limits = listOf(null, ImportLimit { false })
        limits.forEach { limit ->
            val stalled = Stalled()
            val uri = Uri.parse("content://cloud/report-$limit.bin")
            shadowOf(context.contentResolver).registerInputStream(uri, stalled)
            var name = ""
            val copying = launch(Dispatchers.IO) { repo.importAttachment(uri, limit = limit) }
            try {
                until("copying") { stalled.waiting.count == 0L }
                name = inbox.list().orEmpty().single()
                copying.cancel()
                until("the read still hangs") { inbox.list().orEmpty().isEmpty() }
                // A file that takes the free name meanwhile isn't the copy's to remove.
                File(inbox, name).writeText("mine")
            } finally {
                // Also when a check failed: nothing else ends the read.
                stalled.resume.countDown()
            }
            copying.join()
            assertEquals(listOf(name), inbox.list().orEmpty().toList())
            assertEquals("mine", File(inbox, name).readText())
            File(inbox, name).delete()
        }
    }

    @Test
    fun `a file picked from the workspace that is in place isn't copied, and dropping it leaves it there`() = runBlocking<Unit> {
        // Under another name, so Robolectric doesn't start the real provider: only its address matters here.
        val context = object : android.content.ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getPackageName() = "test.locus"
        }
        val root = Files.createTempDirectory("import").toFile()
        val repo = WorkspaceRepository(context, Workspace(File(root, "workspace").apply { mkdirs() }, File(root, "trash")), Dispatchers.IO)
        val own = File(root, "workspace/app/demo.bin").apply { parentFile!!.mkdirs(); writeText("the user's own") }
        val uri = android.provider.DocumentsContract.buildDocumentUri("${context.packageName}.workspace", "app/demo.bin")
        shadowOf(context.contentResolver).registerInputStream(uri, "the user's own".byteInputStream())
        val kept = repo.importAttachment(uri, limit = ImportLimit(inPlace = { it == own.canonicalFile }) { false })
        assertEquals(own.canonicalPath, kept.path)
        repo.discardImported(kept)
        assertEquals("the user's own", own.readText())
        // Somewhere else than the session's folder: a copy, as any other file, and that one goes when it's dropped.
        val copy = repo.importAttachment(uri, limit = ImportLimit { false })
        assertEquals("inbox", File(copy.path).parentFile?.name)
        repo.discardImported(copy)
        assertEquals(emptyList(), File(root, "workspace/inbox").list().orEmpty().toList())
        assertEquals("the user's own", own.readText())
    }
}
