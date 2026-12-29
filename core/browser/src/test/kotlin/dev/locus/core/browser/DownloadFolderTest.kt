package dev.locus.core.browser

import dev.locus.core.agent.tools.Workspace
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadFolderTest {
    private val tmp = Files.createTempDirectory("locus-downloads").toFile().canonicalFile
    private val ws = Workspace(File(tmp, "workspace"), File(tmp, "trash"))
    private val folder = DownloadFolder(ws)
    private val dir = File(ws.base, Transfers.DOWNLOAD_DIR)

    @After
    fun cleanUp() {
        tmp.deleteRecursively()
    }

    private fun files() = dir.listFiles().orEmpty().associate { it.name to it.readText() }

    @Test
    fun `downloads with one name running at once each keep their own file`() = runTest {
        // Two chats' browsers save into the same folder.
        val answer = CompletableDeferred<Unit>()
        val first = async { folder.save("report.pdf", "example.com") { answer.await(); ws.write(it) { out -> out.write("one".toByteArray()) } } }
        val second = async { DownloadFolder(ws).save("report.pdf", "example.com") { answer.await(); ws.write(it) { out -> out.write("two".toByteArray()) } } }
        runCurrent()
        answer.complete(Unit)
        assertEquals(setOf("report.pdf", "report (2).pdf"), setOf(first.await().name, second.await().name))
        assertEquals(setOf("one", "two"), files().values.toSet())
        // Known as a download in every later chat (docs/design/taint.md, "Files from outside").
        files().keys.forEach { assertEquals("a file downloaded from example.com", ws.origins.of("${Transfers.DOWNLOAD_DIR}/$it")?.label) }
    }

    @Test
    fun `a saved page is known by its site, and what it replaces can be restored`() {
        val file = File(ws.base, "page.md").apply { writeText("mine") }
        SavePaths.prepare(ws, file, "https://www.example.com/a?b")
        assertEquals("a file downloaded from example.com", ws.origins.of("page.md")?.label)
        ws.restore(ws.trashEntries().single().id)
        assertEquals("mine", file.readText())
        assertEquals(null, ws.origins.of("page.md"))
    }

    @Test
    fun `a download that fails or is stopped removes its own file only`() = runTest {
        val answer = CompletableDeferred<Unit>()
        val good = async { folder.save("a.txt", "example.com") { answer.await(); ws.write(it) { out -> out.write("good".toByteArray()) } } }
        runCurrent()
        assertFailsWith<IOException> { folder.save("a.txt", "example.com") { throw IOException("HTTP 500") } }
        val stopped = launch { folder.save("a.txt", "example.com") { CompletableDeferred<Unit>().await() } }
        runCurrent()
        assertEquals(setOf("a.txt", "a (2).txt"), files().keys)
        stopped.cancelAndJoin()
        answer.complete(Unit)
        good.await()
        assertEquals(mapOf("a.txt" to "good"), files())
    }

    @Test
    fun `history within a page ends the wait for that entry only`() {
        assertTrue(PageLoads.withinPage("https://app.example/list", "https://app.example/list"))
        assertFalse(PageLoads.withinPage("https://app.example/list", "https://app.example/item/1"))
        assertFalse(PageLoads.withinPage(null, "https://app.example/list"))
    }
}
