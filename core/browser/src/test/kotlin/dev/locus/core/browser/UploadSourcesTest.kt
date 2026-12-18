package dev.locus.core.browser

import dev.locus.core.agent.ToolException
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.JvmNoFollowOpener
import dev.locus.core.model.NoFollowFiles
import dev.locus.core.model.NoFollowOpener
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * browser_upload reads its files after the approval, through the workspace (#597): a link a Linux program put at
 * an approved name, or a folder it swapped for one at the open, is refused, and the page's file picker gets
 * Locus's own copies rather than workspace paths. The swap happens inside the opener, exactly at the open.
 */
class UploadSourcesTest {
    private val tmp: File = Files.createTempDirectory("upload-sources").toFile().canonicalFile

    /** Locus's own folder holding the workspace (`files/`), which Linux can't name. */
    private val files = File(tmp, "files")
    private val workspace = Workspace(File(files, "workspace"), File(tmp, "trash"))
    private val cache = File(tmp, "cache/browser-uploads")
    private val sources = UploadSources(workspace, cache)
    private val private = File(files, "databases").apply { mkdirs(); File(this, "cv.pdf").writeText("SECRET-ROW") }
    private val docs = File(workspace.base, "docs").apply { mkdirs() }
    private val cv = File(docs, "cv.pdf").apply { writeText("%PDF cv") }
    private val saved = NoFollowFiles.opener
    private var raced = false

    @After
    fun cleanup() {
        NoFollowFiles.opener = saved
        tmp.deleteRecursively()
    }

    /** Reports where each descriptor is, as the Android opener does, and swaps [folder] for a link to Locus's data at the next open. */
    private fun race(folder: File) {
        var armed = true
        NoFollowFiles.opener = object : NoFollowOpener by JvmNoFollowOpener {
            override fun kernelPath(dir: Path): String = dir.toRealPath().toString()

            override fun openRead(path: Path): NoFollowOpener.Reading {
                val swap = armed.also { armed = false }
                val aside = File(folder.parentFile, folder.name + ".real")
                if (swap) {
                    raced = true
                    Files.move(folder.toPath(), aside.toPath())
                    Files.createSymbolicLink(folder.toPath(), private.toPath())
                }
                try {
                    val inner = JvmNoFollowOpener.read(path)
                    val real = path.toRealPath().toString()
                    return object : NoFollowOpener.Reading by inner {
                        override val realPath: String = real
                    }
                } finally {
                    if (swap) {
                        Files.delete(folder.toPath())
                        Files.move(aside.toPath(), folder.toPath())
                    }
                }
            }
        }
    }

    @Test
    fun `approved files are read through the workspace, and the picker gets copies outside it`() {
        assertEquals("%PDF cv", sources.read(listOf(cv)).single().decodeToString())
        val copy = sources.copies(listOf(cv)).files.single()
        assertEquals("cv.pdf", copy.name)
        assertEquals("%PDF cv", copy.readText())
        assertTrue(copy.canonicalPath.startsWith(cache.canonicalPath + File.separator), copy.path)

        // A link put at an approved name after the approval, leading out of the workspace.
        val planted = File(docs, "photo.jpg").also { Files.createSymbolicLink(it.toPath(), File(private, "cv.pdf").toPath()) }
        assertFailsWith<ToolException> { sources.read(listOf(planted)) }
        assertFailsWith<ToolException> { sources.copies(listOf(planted)) }

        // The folder swapped for a link to Locus's data exactly at the open, for the input and for the picker.
        race(docs)
        val error = assertFailsWith<ToolException> { sources.read(listOf(cv)) }
        assertTrue(raced)
        assertTrue("link" in error.message.orEmpty(), error.message)
        race(docs)
        assertFailsWith<ToolException> { sources.copies(listOf(cv)) }
        assertFalse(cache.walkTopDown().filter { it.isFile }.any { "SECRET" in it.readText() }, "nothing of Locus's data copied")
    }

    @Test
    fun `each set is a folder of its own, removed when its session closes, and the cache is cleared at the next start`() {
        val first = sources.copies(listOf(cv))
        val second = sources.copies(listOf(cv))
        assertTrue(first.set != second.set)
        assertTrue(first.set.parentFile.canonicalFile == cache.canonicalFile)
        sources.discard(first.set)
        assertFalse(first.set.exists())
        assertTrue(second.files.single().exists())
        // A new run's first upload: what the last one left is gone.
        UploadSources(workspace, cache)
        assertFalse(second.set.exists())
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `a file that grew past the limit since the approval is refused`() {
        val big = File(docs, "big.bin").apply { writeBytes(ByteArray((Transfers.MAX_UPLOAD_BYTES + 1).toInt())) }
        val error = assertFailsWith<ToolException> { sources.read(listOf(big)) }
        assertTrue("limit" in error.message.orEmpty(), error.message)
    }
}
