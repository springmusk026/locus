package dev.locus.core.data.repository

import dev.locus.core.agent.ToolException
import dev.locus.core.agent.tools.TrashEntry
import dev.locus.core.data.acp.AttachRefusal
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Workspace screen's file operations: listing, previews, and delete/restore through the trash. */
class WorkspaceRepositoryTest {
    @Test
    fun `lists folders first, then files by name, case-insensitively`() = runTest {
        val g = TestGraph(backgroundScope)
        val ws = g.workspace
        ws.resolve("b.txt").writeText("b")
        ws.resolve("A.txt").writeText("a")
        ws.resolve("zoo").mkdirs()
        val entries = g.workspaceRepository.list(".")
        assertEquals(listOf("zoo", "A.txt", "b.txt"), entries.map { it.name })
        assertTrue(entries.first().isDirectory)
        assertEquals(1, entries.last().size)
    }

    @Test
    fun `previews text and refuses binary`() = runTest {
        val g = TestGraph(backgroundScope)
        g.workspace.resolve("notes.md").writeText("# Notes\nhello")
        g.workspace.resolve("photo.bin").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0, 0x47))
        assertEquals("# Notes\nhello", g.workspaceRepository.preview("notes.md"))
        assertEquals("# No", g.workspaceRepository.preview("notes.md", maxChars = 4))
        assertNull(g.workspaceRepository.preview("photo.bin"))
    }

    @Test
    fun `recent files skip hidden folders and dependency trees`() = runTest {
        val g = TestGraph(backgroundScope)
        val ws = g.workspace
        fun write(path: String, at: Long) = ws.resolve(path).apply { parentFile.mkdirs(); writeText(path); setLastModified(at) }
        write("report.md", 1_000_000)
        write("src/app.py", 3_000_000)
        write("node_modules/lib/index.js", 9_000_000)
        write(".git/HEAD", 9_000_000)
        write(".hidden", 9_000_000)
        assertEquals(listOf("src/app.py", "report.md"), g.workspaceRepository.recent(5).map { it.path })
        assertEquals(1, g.workspaceRepository.recent(1).size)
    }

    @Test
    fun `deleting goes to the trash and restoring puts it back, trashing whatever took its place`() = runTest {
        val g = TestGraph(backgroundScope)
        val repo = g.workspaceRepository
        g.workspace.resolve("docs").mkdirs()
        g.workspace.resolve("docs/plan.md").writeText("v1")

        repo.delete("docs/plan.md")
        assertFalse(g.workspace.resolve("docs/plan.md").exists())
        val deleted = repo.trash().single()
        assertEquals("docs/plan.md", deleted.originalPath)
        assertEquals(TrashEntry.Reason.DELETED, deleted.reason)

        g.workspace.resolve("docs/plan.md").writeText("v2")
        assertEquals("docs/plan.md", repo.restore(deleted.id))
        assertEquals("v1", g.workspace.resolve("docs/plan.md").readText())
        // The newer file that stood in the way is kept, not lost.
        val displaced = repo.trash().single()
        assertEquals(TrashEntry.Reason.MOVED_OVER, displaced.reason)

        repo.purge(displaced.id)
        assertTrue(repo.trash().isEmpty())
        assertEquals("v1", g.workspace.resolve("docs/plan.md").readText())
    }

    @Test
    fun `a link is listed by its own path, opens what it leads to, and is what a delete removes`() = runTest {
        val g = TestGraph(backgroundScope)
        val repo = g.workspaceRepository
        g.workspace.resolve("drafts").mkdirs()
        g.workspace.resolve("drafts/final.md").writeText("final")
        val sub = g.workspace.resolve("sub").apply { mkdirs() }
        Files.createSymbolicLink(File(sub, "notes.md").toPath(), g.workspace.resolve("drafts/final.md").toPath())
        Files.createSymbolicLink(File(g.workspace.base, "latest").toPath(), g.workspace.resolve("drafts").toPath())
        assertEquals("latest", repo.list(".").single { it.name == "latest" }.path)
        assertEquals(listOf("final.md"), repo.list("latest").map { it.name })
        val entry = repo.list("sub").single()
        assertEquals("sub/notes.md", entry.path)
        assertEquals("final", repo.preview(entry.path))
        // Open with and Share name the file to other apps by this path.
        assertEquals("final", dev.locus.core.data.provider.WorkspaceDocuments(g.workspace).fileFor(entry.path).readText())

        repo.delete(entry.path)
        repo.delete("latest")
        assertEquals(emptyList(), repo.list("sub"))
        assertEquals("final", g.workspace.resolve("drafts/final.md").readText())
        assertEquals(setOf("sub/notes.md", "latest"), repo.trash().map { it.originalPath }.toSet())
    }

    @Test
    fun `a whole folder round-trips through the trash`() = runTest {
        val g = TestGraph(backgroundScope)
        g.workspace.resolve("site/css").mkdirs()
        g.workspace.resolve("site/index.html").writeText("<h1>hi</h1>")
        g.workspace.resolve("site/css/a.css").writeText("body{}")
        g.workspaceRepository.delete("site")
        val entry = g.workspaceRepository.trash().single()
        assertTrue(entry.isDirectory)
        g.workspaceRepository.restore(entry.id)
        assertEquals("body{}", g.workspace.resolve("site/css/a.css").readText())
    }

    @Test
    fun `paths outside the workspace are refused, through dot-dot or a symlink`() = runTest {
        val g = TestGraph(backgroundScope)
        val outside = File(g.root, "outside").apply { mkdirs() }
        File(outside, "secret.txt").writeText("secret")
        val repo = g.workspaceRepository

        assertFailsWith<ToolException> { repo.list("../outside") }
        assertFailsWith<ToolException> { repo.preview("../outside/secret.txt") }
        assertFailsWith<ToolException> { repo.delete("../../files/agent-home") }
        assertFailsWith<ToolException> { repo.preview("docs/../../outside/secret.txt") }

        val link = g.workspace.resolve(".").toPath().resolve("link")
        val linked = runCatching { Files.createSymbolicLink(link, outside.toPath()) }.isSuccess
        if (linked) {
            assertFailsWith<ToolException> { repo.preview("link/secret.txt") }
            assertFailsWith<ToolException> { repo.delete("link/secret.txt") }
            // The link itself is in the workspace: only it goes.
            repo.delete("link")
            assertFalse(Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        }
        assertTrue(File(outside, "secret.txt").exists())
        // A leading slash means the workspace root, not the filesystem's.
        assertEquals(g.workspace.resolve("."), g.workspace.resolve("/"))
    }

    private val project = dev.locus.core.model.ChatScopeSpec("p1", "projects/garden", dev.locus.core.model.MemoryScope.PROJECT_AND_GLOBAL)

    /** What a chat's file tools find at [path]: inside the project's folder in a project chat. */
    private fun TestGraph.toolsSee(scope: dev.locus.core.model.ChatScopeSpec?, path: String): File =
        dev.locus.core.agent.ChatScope.with(scope) { workspace.resolve(path) }

    @Test
    fun `a project chat's attachment goes into the project's folder, under the path its tools resolve`() = runTest {
        val g = TestGraph(backgroundScope)
        val a = g.workspaceRepository.saveAttachment("Nepoflix-main.zip", "application/zip", project) { it.write("zip".toByteArray()) }
        assertEquals("inbox/Nepoflix-main.zip", a.workspacePath)
        assertEquals(g.workspace.base.resolve("projects/garden/inbox/Nepoflix-main.zip").path, a.path)
        // The path the model is told is the file read_file and ls find in that chat.
        val seen = g.toolsSee(project, a.workspacePath)
        assertEquals(File(a.path).canonicalFile, seen)
        assertEquals("zip", seen.readText())
        assertFalse(g.workspace.base.resolve("inbox/Nepoflix-main.zip").exists())
    }

    @Test
    fun `outside projects an attachment goes into the workspace's inbox as before`() = runTest {
        val g = TestGraph(backgroundScope)
        g.workspace.resolve("inbox").mkdirs()
        g.workspace.resolve("inbox/notes.txt").writeText("old")
        val a = g.workspaceRepository.saveAttachment("notes.txt", "text/plain", null) { it.write("new".toByteArray()) }
        assertEquals("inbox/notes (1).txt", a.workspacePath)
        assertEquals(g.workspace.base.resolve("inbox/notes (1).txt").path, a.path)
        assertEquals("new", g.toolsSee(null, a.workspacePath).readText())
        assertEquals(3L, a.sizeBytes)
    }

    @Test
    fun `an attachment waiting in a chat moved into a project is brought into the project's folder`() = runTest {
        val g = TestGraph(backgroundScope)
        val before = g.workspaceRepository.saveAttachment("data.csv", "text/csv", null) { it.write("a,b".toByteArray()) }
        val after = g.workspaceRepository.attachmentFor(before, project)
        assertEquals("inbox/data.csv", after.workspacePath)
        assertEquals("a,b", g.toolsSee(project, after.workspacePath).readText())
        assertEquals(File(after.path).canonicalFile, g.toolsSee(project, after.workspacePath))
        assertEquals("text/csv", after.mimeType)
    }

    @Test
    fun `a recording is attached as one, and stays one when its chat moves into a project`() = runTest {
        val g = TestGraph(backgroundScope)
        // Not a real recording: the phone can't read its length, and it is attached all the same.
        val before = g.workspaceRepository.saveAttachment("note.opus", "application/octet-stream", null) { it.write("x".toByteArray()) }
        assertEquals(dev.locus.core.model.AudioInfo(dev.locus.core.model.AudioType.OGG), before.audio)
        assertEquals(before.audio, g.workspaceRepository.attachmentFor(before, project).audio)
        assertNull(g.workspaceRepository.saveAttachment("data.csv", "text/csv", null) { it.write("a,b".toByteArray()) }.audio)
    }

    @Test
    fun `an attachment waiting in a chat moved out of a project keeps its file, under its workspace path`() = runTest {
        val g = TestGraph(backgroundScope)
        val before = g.workspaceRepository.saveAttachment("data.csv", "text/csv", project) { it.write("a,b".toByteArray()) }
        val after = g.workspaceRepository.attachmentFor(before, null)
        assertEquals("projects/garden/inbox/data.csv", after.workspacePath)
        assertEquals(before.path, after.path)
        assertEquals("a,b", g.toolsSee(null, after.workspacePath).readText())
        // Nothing was copied.
        assertFalse(g.workspace.base.resolve("inbox/data.csv").exists())
    }

    @Test
    fun `a limited import refuses a credential's name before reading a byte, and stops a stream past the free space`() = runTest {
        val g = TestGraph(backgroundScope)
        val limit = ImportLimit(freeBytes = { 2_000 }, refuseName = { it == ".env" })
        var opened = false
        val credential = assertFailsWith<AttachmentRefusedException> {
            g.workspaceRepository.importStream(".env", "text/plain", declaredSize = 10, limit = limit) { opened = true; "KEY=1".byteInputStream() }
        }
        assertEquals(AttachRefusal.SECRET, credential.why)
        assertFalse(opened, "nothing read")
        // Said to be larger than the room there is: refused before it's opened.
        assertFailsWith<AttachmentRefusedException> {
            g.workspaceRepository.importStream("movie.mp4", "video/mp4", declaredSize = 5_000_000_000, limit = limit) { opened = true; java.io.InputStream.nullInputStream() }
        }.also { assertEquals(AttachRefusal.NO_SPACE, it.why) }
        assertFalse(opened)
        // Size unknown (or wrong): the copy stops where the room ends, and nothing is left behind.
        var read = 0L
        val endless = object : java.io.InputStream() {
            override fun read(): Int = 1.also { read++ }
            override fun read(b: ByteArray, off: Int, len: Int): Int { java.util.Arrays.fill(b, off, off + len, 1); read += len; return len }
        }
        assertFailsWith<AttachmentRefusedException> {
            g.workspaceRepository.importStream("stream.bin", "application/octet-stream", declaredSize = null, limit = limit) { endless }
        }.also { assertEquals(AttachRefusal.NO_SPACE, it.why) }
        assertTrue(read < 100_000, "read $read bytes")
        assertTrue(g.workspace.resolve("inbox").listFiles().orEmpty().isEmpty(), "the part copied was removed")
        // With room for it, it's copied as before.
        val ok = g.workspaceRepository.importStream("notes.txt", "text/plain", declaredSize = 5, limit = limit) { "hello".byteInputStream() }
        assertEquals("hello", File(ok.path).readText())
    }

    @Test
    fun `a limited import on a full phone says so, before the copy or when the space runs out, and leaves nothing`() = runTest {
        val g = TestGraph(backgroundScope)
        val limit = ImportLimit(freeBytes = { 1_998 }, refuseName = { false })
        var opened = false
        val full = assertFailsWith<AttachmentRefusedException> {
            g.workspaceRepository.importStream("video.mp4", "video/mp4", declaredSize = 1_000, limit = limit) { opened = true; java.io.InputStream.nullInputStream() }
        }
        assertEquals("video.mp4" to AttachRefusal.NO_SPACE, full.name to full.why)
        assertFalse(opened, "refused before it's opened")
        g.workspaceRepository.importStream("notes.txt", "text/plain", declaredSize = 999, limit = limit) { "hello".byteInputStream() }
        // The size isn't known, and the phone fills up half-way, as Android says it.
        val ranOut = assertFailsWith<AttachmentRefusedException> {
            g.workspaceRepository.importStream("stream.bin", "application/octet-stream", declaredSize = null, limit = limit) {
                failingHalfWay(why = "write failed: ENOSPC (No space left on device)")
            }
        }
        assertEquals("stream.bin" to AttachRefusal.NO_SPACE, ranOut.name to ranOut.why)
        assertEquals(listOf("notes.txt"), g.workspace.resolve("inbox").list()?.toList())
    }

    @Test
    fun `an import leaves the phone its reserve, and room for the copies made to send the file`() = runTest {
        val g = TestGraph(backgroundScope)
        val mb = 1024L * 1024
        // All but 500 MB; on a phone as full as that a small file still goes, and never the last of the space.
        assertEquals(listOf(1_500 * mb, 25 * mb, 25 * mb, 5 * mb), listOf(2_000 * mb, 510 * mb, 400 * mb, 10 * mb).map(CopyRoom::of))
        val limit = ImportLimit(freeBytes = { CopyRoom.RESERVE + CopyRoom.SMALL + 3_000 }, needs = { it * 3 }, refuseName = { false })
        val most = (CopyRoom.SMALL + 3_000) / 3
        suspend fun import(declared: Long?, bytes: Long) =
            g.workspaceRepository.importStream("a.bin", "application/octet-stream", declaredSize = declared, limit = limit) { zeros(bytes) }
        assertEquals(AttachRefusal.NO_SPACE, assertFailsWith<AttachmentRefusedException> { import(most + 1, 1) }.why)
        // Of unknown size, or larger than it said: stopped there.
        assertEquals(AttachRefusal.NO_SPACE, assertFailsWith<AttachmentRefusedException> { import(null, most + 1) }.why)
        assertEquals(AttachRefusal.NO_SPACE, assertFailsWith<AttachmentRefusedException> { import(10, most + 1) }.why)
        assertEquals(emptyList(), g.workspace.resolve("inbox").list().orEmpty().toList())
        assertEquals(most, File(import(null, most).path).length())
    }

    private fun zeros(size: Long) = object : java.io.InputStream() {
        var left = size
        override fun read(): Int = if (left-- > 0) 0 else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int = if (left <= 0) -1 else minOf(len.toLong(), left).toInt().also { left -= it }
    }

    /** A source that gives [before] bytes, then fails the way a provider that goes away does. */
    private fun failingHalfWay(before: Int = 4096, why: String = "provider went away") = object : java.io.InputStream() {
        var left = before
        override fun read(): Int = if (left-- > 0) 1 else throw java.io.IOException(why)
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) throw java.io.IOException(why)
            val n = minOf(len, left)
            java.util.Arrays.fill(b, off, off + n, 1)
            left -= n
            return n
        }
    }

    @Test
    fun `an attachment whose read fails half-way leaves no partial file, and the next one gets the plain name`() = runTest {
        val g = TestGraph(backgroundScope)
        assertFailsWith<java.io.IOException> {
            failingHalfWay().use { source -> g.workspaceRepository.saveAttachment("report.pdf", "application/pdf", null) { source.copyTo(it) } }
        }
        assertTrue(g.workspace.resolve("inbox").listFiles().orEmpty().isEmpty(), "the partial copy was removed")
        val next = g.workspaceRepository.saveAttachment("report.pdf", "application/pdf", null) { it.write("pdf".toByteArray()) }
        assertEquals("inbox/report.pdf", next.workspacePath)
    }

    @Test
    fun `a limited import whose read fails half-way leaves no partial file, and the next one gets the plain name`() = runTest {
        val g = TestGraph(backgroundScope)
        val limit = ImportLimit(refuseName = { false })
        assertFailsWith<java.io.IOException> {
            g.workspaceRepository.importStream("report.pdf", "application/pdf", declaredSize = null, limit = limit) { failingHalfWay() }
        }
        assertTrue(g.workspace.resolve("inbox").listFiles().orEmpty().isEmpty(), "the partial copy was removed")
        val next = g.workspaceRepository.importStream("report.pdf", "application/pdf", declaredSize = 3, limit = limit) { "pdf".byteInputStream() }
        assertEquals("inbox/report.pdf", next.workspacePath)
    }

    @Test
    fun `a failed import never removes or writes into a file something else made at its name`() = runTest {
        val g = TestGraph(backgroundScope)
        val limit = ImportLimit(refuseName = { false })
        val theirs = File(g.workspace.resolve("inbox").apply { mkdirs() }, "report.pdf")
        // Another writer takes the free name while the source is being opened, and then the source fails half-way.
        assertFailsWith<java.io.IOException> {
            g.workspaceRepository.importStream("report.pdf", "application/pdf", declaredSize = null, limit = limit) {
                theirs.writeText("theirs")
                failingHalfWay()
            }
        }
        assertEquals("theirs", theirs.readText())
        assertEquals(listOf("report.pdf"), g.workspace.resolve("inbox").list()?.toList(), "only the other writer's file is left")

        // The source can't even be opened, after the other writer took the name: theirs stays too.
        theirs.delete()
        assertFailsWith<java.io.IOException> {
            g.workspaceRepository.importStream("report.pdf", "application/pdf", declaredSize = null, limit = limit) {
                theirs.writeText("theirs again")
                throw java.io.IOException("provider went away")
            }
        }
        assertEquals("theirs again", theirs.readText())
    }

    @Test
    fun `an attachment brought into a project is never copied through a swapped inbox`() = runTest {
        val g = TestGraph(backgroundScope)
        val before = g.workspaceRepository.saveAttachment("data.csv", "text/csv", null) { it.write("a,b".toByteArray()) }
        val private = File(g.context.filesDir, "databases").apply { mkdirs() }
        File(private, "data.csv").writeText("SECRET-ROW")
        dev.locus.core.data.ReadRace().use { race ->
            race.arm(g.workspace.base.resolve("inbox"), private)
            val error = assertFailsWith<ToolException> { g.workspaceRepository.attachmentFor(before, project) }
            assertTrue(race.raced)
            assertTrue("link" in error.message.orEmpty(), error.message)
        }
        val projectInbox = g.workspace.base.resolve("projects/garden/inbox")
        assertTrue(projectInbox.walkTopDown().filter { it.isFile }.none { "SECRET" in it.readText() }, "nothing copied from Locus's data")
    }

    @Test
    fun `export and save_file never copy through a link, and leave the destination unopened when refused`() = runTest {
        val g = TestGraph(backgroundScope)
        val private = File(g.context.filesDir, "databases").apply { mkdirs() }
        File(private, "report.md").writeText("SECRET-ROW")
        val docs = g.workspace.resolve("docs").apply { mkdirs() }
        val report = File(docs, "report.md").apply { writeText("# Report") }
        val out = java.io.ByteArrayOutputStream()
        assertTrue(g.workspaceRepository.copyOut(report) { out })
        assertEquals("# Report", out.toString())
        assertFalse(g.workspaceRepository.copyOut(report) { null }, "nothing to write to")

        var opened = false
        // A link at the name, leading out of the workspace.
        val planted = File(docs, "planted.md").also { Files.createSymbolicLink(it.toPath(), File(private, "report.md").toPath()) }
        assertFailsWith<ToolException> { g.workspaceRepository.copyOut(planted) { opened = true; java.io.ByteArrayOutputStream() } }
        // The folder swapped for a link to Locus's data at the open.
        dev.locus.core.data.ReadRace().use { race ->
            race.arm(docs, private)
            val error = assertFailsWith<ToolException> { g.workspaceRepository.copyOut(report) { opened = true; java.io.ByteArrayOutputStream() } }
            assertTrue(race.raced)
            assertTrue("link" in error.message.orEmpty(), error.message)
        }
        assertFalse(opened, "the destination was never opened")
    }

    @Test
    fun `a refused or failed save removes the document the picker made and says why`() = runTest {
        val g = TestGraph(backgroundScope)
        val private = File(g.context.filesDir, "databases").apply { mkdirs() }
        File(private, "report.md").writeText("SECRET-ROW")
        val docs = g.workspace.resolve("docs").apply { mkdirs() }
        val report = File(docs, "report.md").apply { writeText("# Report") }
        var discarded = 0
        val out = java.io.ByteArrayOutputStream()
        assertTrue(g.workspaceRepository.saveOut(report, { out }) { discarded++ })
        assertEquals("# Report", out.toString())
        assertEquals(0, discarded)

        // A link at the name: refused, the document removed.
        val planted = File(docs, "planted.md").also { Files.createSymbolicLink(it.toPath(), File(private, "report.md").toPath()) }
        assertFailsWith<ToolException> { g.workspaceRepository.saveOut(planted, { java.io.ByteArrayOutputStream() }) { discarded++ } }
        assertEquals(1, discarded)

        // The destination failing part way: a ToolException with the reason, not a cancel, and the document removed.
        val broken = object : java.io.OutputStream() {
            override fun write(b: Int) = throw java.io.IOException("No space left on the drive")
        }
        val error = assertFailsWith<ToolException> { g.workspaceRepository.saveOut(report, { broken }) { discarded++ } }
        assertEquals("No space left on the drive", error.message)
        assertEquals(2, discarded)
    }
}
