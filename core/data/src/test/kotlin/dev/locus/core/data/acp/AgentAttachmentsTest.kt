package dev.locus.core.data.acp

import kotlinx.coroutines.test.runTest
import dev.locus.core.testing.TestVault
import dev.locus.core.testing.TestGraph
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.remote.RemoteEntry
import dev.locus.core.remote.RemoteFs
import dev.locus.core.remote.RemoteStat
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Attaching any file to a coding agent's message (docs/design/unified-agent-chats.md, "Attachments"): the block each
 * capability calls for, the copy's name and place, large files, credentials kept back, and the JSON per the ACP schema.
 */
class AgentAttachmentsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val none = AttachCaps(image = false, audio = false, embedded = false)
    private val all = AttachCaps(image = true, audio = true, embedded = true)
    private val day = LocalDate.of(2026, 12, 16)

    private fun file(name: String, mime: String, size: Long = 100, text: Boolean = false) = AttachFile(name, mime, size, text)

    @Test
    fun `each capability picks its block, and a link is the way for everything else`() {
        val png = file("shot.png", "image/png")
        val wav = file("note.wav", "audio/wav")
        val pdf = file("spec.pdf", "application/pdf")
        val log = file("build.log", "text/plain", text = true)
        // Pictures and recordings as themselves only when the agent says it takes them.
        assertEquals(AttachPlan.Image, AttachPlanner.plan(png, all, canCopy = true))
        assertEquals(AttachPlan.Link, AttachPlanner.plan(png, none, canCopy = true))
        assertEquals(AttachPlan.Audio, AttachPlanner.plan(wav, all, canCopy = true))
        assertEquals(AttachPlan.Link, AttachPlanner.plan(wav, none, canCopy = true))
        // Anything else is a copy the agent reads, whatever it advertises: every agent takes resource links.
        assertEquals(AttachPlan.Link, AttachPlanner.plan(pdf, none, canCopy = true))
        assertEquals(AttachPlan.Link, AttachPlanner.plan(log, all, canCopy = true))
        // No folder to copy into: small text inline when the agent takes embedded context, else refused.
        assertEquals(AttachPlan.Embed, AttachPlanner.plan(log, all, canCopy = false))
        assertEquals(AttachPlan.Refuse(AttachRefusal.NO_ROUTE), AttachPlanner.plan(log, none, canCopy = false))
        assertEquals(AttachPlan.Refuse(AttachRefusal.NO_ROUTE), AttachPlanner.plan(pdf, all, canCopy = false))
        assertEquals(AttachPlan.Refuse(AttachRefusal.NO_ROUTE), AttachPlanner.plan(log.copy(size = AgentAttachments.MAX_EMBED + 1), all, canCopy = false))
        // A credential never goes.
        assertEquals(AttachPlan.Refuse(AttachRefusal.SECRET), AttachPlanner.plan(file(".env", "text/plain", text = true), all, canCopy = true))
        assertEquals(AttachPlan.Refuse(AttachRefusal.SECRET), AttachPlanner.plan(file("id_ed25519", "application/octet-stream"), all, canCopy = true))
    }

    @Test
    fun `a copy takes the first free name, in a dated folder`() {
        val taken = setOf("report.pdf", "report (2).pdf", "Makefile")
        assertEquals("notes.md", AttachPlanner.freeName("notes.md") { it in taken })
        assertEquals("report (3).pdf", AttachPlanner.freeName("report.pdf") { it in taken })
        assertEquals("Makefile (2)", AttachPlanner.freeName("Makefile") { it in taken })
        assertEquals("attachments/2026-12-16", AttachPlanner.folderFor(day))
        assertEquals("passwd", AgentAttachments.safeName("../../etc/passwd"))
        assertEquals("bashrc", AgentAttachments.safeName(".bashrc"))
    }

    private val workspace by lazy { Workspace(File(tmp.root, "workspace"), File(tmp.root, "trash")) }

    /** Where files being sent are copied to, beside the workspace: Locus's cache. */
    private val snapshots by lazy { File(tmp.root, "cache/agent-files") }

    private fun attachments(fs: RemoteFs? = null, vault: Collection<String> = emptyList(), free: (File) -> Long = File::getUsableSpace) = AgentAttachments(
        workspace,
        remote = { _, block -> block(fs ?: error("no SSH here")) },
        vaultValues = { vault },
        snapshots = snapshots,
        freeBytes = free,
    )

    private fun picked(name: String, bytes: ByteArray, mime: String): AgentAttachments.Pending {
        val f = File(tmp.newFolder(), name).apply { writeBytes(bytes) }
        return AgentAttachments.Pending(name, f.path, mime, f.length())
    }

    @Test
    fun `on the phone the file is copied into the session's folder, beside an earlier one of the same name, and linked`() = runBlocking<Unit> {
        val folder = File(workspace.base, "projects/garden-app/attachments/2026-12-16").apply { mkdirs() }
        File(folder, "spec.pdf").writeText("older")
        val where = ExternalWhere.Phone("projects/garden-app")
        val result = attachments().blocks(where, none, listOf(picked("spec.pdf", ByteArray(2048) { 1 }, "application/pdf")), day).single()
        val sent = assertIs<AttachResult.Sent>(result)
        assertEquals(2048, File(folder, "spec (2).pdf").length())
        assertEquals("older", File(folder, "spec.pdf").readText())
        assertEquals(
            json("""{"type":"resource_link","uri":"file:///workspace/projects/garden-app/attachments/2026-12-16/spec (2).pdf","name":"spec (2).pdf","mimeType":"application/pdf","size":2048}"""),
            sent.block.toJson(),
        )
        assertEquals(File(folder, "spec (2).pdf").canonicalPath, File(sent.shown.path).canonicalPath)
    }

    @Test
    fun `a picture goes as a picture to an agent that takes them, and a recording as audio`() = runBlocking<Unit> {
        val where = ExternalWhere.Phone("projects/garden-app")
        val (shot, note) = attachments().blocks(where, all, listOf(picked("a.png", byteArrayOf(1, 2, 3), "image/png"), picked("n.wav", byteArrayOf(4, 5), "audio/wav")), day)
        assertEquals(json("""{"type":"image","data":"AQID","mimeType":"image/png"}"""), assertIs<AttachResult.Sent>(shot).block.toJson())
        assertEquals(json("""{"type":"audio","data":"BAU=","mimeType":"audio/wav"}"""), assertIs<AttachResult.Sent>(note).block.toJson())
        // Nothing was copied for them.
        assertTrue(!File(workspace.base, "projects/garden-app/attachments").exists())
    }

    @Test
    fun `over SSH the file is uploaded into the session's folder on the computer and linked there`() = runBlocking<Unit> {
        val fs = FakeFs().apply { existing += "/home/sam/app/attachments/2026-12-16" to "build.log" }
        val where = ExternalWhere.Ssh("h1", "mac-mini", "/home/sam/app")
        val pick = picked("build.log", "ok\n".toByteArray(), "text/plain")
        val sent = assertIs<AttachResult.Sent>(attachments(fs).blocks(where, none, listOf(pick), day).single())
        assertEquals(listOf("/home/sam/app/attachments/2026-12-16/build (2).log"), fs.uploads)
        assertEquals("file:///home/sam/app/attachments/2026-12-16/build (2).log", (sent.block as AcpPromptBlock.Link).uri)
        // The bubble's chip opens Locus's own copy: the computer's isn't on the phone.
        assertEquals(pick.path, sent.shown.path)
    }

    @Test
    fun `when the computer refuses the upload, small text goes inline if the agent takes it, else the file is refused`() = runBlocking<Unit> {
        val fs = FakeFs(failUploads = true)
        val where = ExternalWhere.Ssh("h1", "mac-mini", "/home/sam/app")
        val pick = picked("build.log", "FAILED: 2 tests\n".toByteArray(), "text/plain")
        val inline = assertIs<AttachResult.Sent>(attachments(fs).blocks(where, all, listOf(pick), day).single())
        assertEquals(json("""{"type":"resource","resource":{"uri":"file:///build.log","text":"FAILED: 2 tests\n","mimeType":"text/plain"}}"""), inline.block.toJson())
        assertEquals(AttachResult.Failed("build.log", AttachRefusal.NO_ROUTE), attachments(fs).blocks(where, none, listOf(pick), day).single())
        val zip = picked("site.zip", byteArrayOf(0, 1, 0, 2), "application/zip")
        assertEquals(AttachResult.Failed("site.zip", AttachRefusal.NO_ROUTE), attachments(fs).blocks(where, all, listOf(zip), day).single())
    }

    @Test
    fun `credentials are kept back with the reason, before the file is read`() = runBlocking<Unit> {
        val where = ExternalWhere.Phone("projects/garden-app")
        val key = picked("deploy.pem", "-----BEGIN PRIVATE KEY-----".toByteArray(), "application/x-pem-file")
        assertEquals(AttachResult.Failed("deploy.pem", AttachRefusal.SECRET), attachments().blocks(where, all, listOf(key), day).single())
        assertTrue(!File(workspace.base, "projects/garden-app/attachments").exists())
    }

    @Test
    fun `a vault value is looked for when the file is attached, and again in what is sent`() = runBlocking<Unit> {
        var scans = 0
        val a = AgentAttachments(workspace, remote = { _, _ -> error("no SSH here") }, vaultValues = { scans++; listOf("sk-live-0123456789abcdef") }, snapshots = snapshots)
        val config = picked("config.yaml", "token: sk-live-0123456789abcdef\n".toByteArray(), "text/yaml")
        val notes = picked("notes.md", "nothing secret\n".toByteArray(), "text/markdown")
        assertEquals(AttachRefusal.SECRET, a.check(File(config.path), config.name))
        assertEquals(null, a.check(File(notes.path), notes.name))
        assertEquals(2, scans)
        // Sending what passed scans the bytes it sends once more (they may have changed since), and sends them.
        assertIs<AttachResult.Sent>(a.blocks(ExternalWhere.Phone("projects/garden-app"), none, listOf(notes), day).single())
        assertEquals(3, scans)
    }

    @Test
    fun `a link planted where the copy goes is never written through`() = runBlocking<Unit> {
        val folder = File(workspace.base, "projects/garden-app/attachments/2026-12-16").apply { mkdirs() }
        val outside = File(tmp.root, "private/locus.db").apply { parentFile.mkdirs() }
        // A dangling link at the copy's name: exists() says no, and writing to it would create locus.db.
        java.nio.file.Files.createSymbolicLink(File(folder, "spec.pdf").toPath(), outside.toPath())
        val sent = assertIs<AttachResult.Sent>(
            attachments().blocks(ExternalWhere.Phone("projects/garden-app"), none, listOf(picked("spec.pdf", ByteArray(16) { 7 }, "application/pdf")), day).single(),
        )
        assertTrue(!outside.exists(), "nothing written through the link")
        assertEquals("spec (2).pdf", (sent.block as AcpPromptBlock.Link).name)
        assertEquals(16, File(folder, "spec (2).pdf").length())
    }

    @Test
    fun `a dated folder swapped for a link is refused, nothing written where it points`() = runBlocking<Unit> {
        val elsewhere = File(tmp.root, "private/app").apply { mkdirs() }
        val attachments = File(workspace.base, "projects/garden-app/attachments").apply { mkdirs() }
        java.nio.file.Files.createSymbolicLink(File(attachments, "2026-12-16").toPath(), elsewhere.toPath())
        val result = attachments().blocks(ExternalWhere.Phone("projects/garden-app"), none, listOf(picked("spec.pdf", ByteArray(16) { 7 }, "application/pdf")), day).single()
        assertEquals(AttachResult.Failed("spec.pdf", AttachRefusal.NO_ROUTE), result)
        assertTrue(elsewhere.listFiles().orEmpty().isEmpty(), "nothing written into the link's target")
    }

    @Test
    fun `on the phone the bubble's chip shows the copy in the workspace, and Locus's inbox copy is removed`() = runBlocking<Unit> {
        val (pick, _) = inboxCopy("spec.pdf", ByteArray(8) { 3 }, "application/pdf")
        val a = attachments()
        val sent = assertIs<AttachResult.Sent>(a.blocks(ExternalWhere.Phone("projects/garden-app"), none, listOf(pick), day).single())
        assertTrue(File(pick.path).exists(), "until the message went, a stopped send can be made again")
        a.sent(listOf(pick), listOf(sent))
        val copy = File(workspace.base, "projects/garden-app/attachments/2026-12-16/spec.pdf")
        assertEquals(copy.canonicalPath, File(sent.shown.path).canonicalPath, "a path on the phone, not the agent's /workspace one")
        assertTrue(!File(pick.path).exists(), "the inbox copy is gone once linked")
    }

    @Test
    fun `a file already in the session's folder is linked where it is, whatever its size, and never removed`() = runBlocking<Unit> {
        val value = "sk-live-0123456789abcdef"
        val where = ExternalWhere.Phone("projects/garden-app")
        val video = File(workspace.base, "projects/garden-app/media/demo.mp4").apply { parentFile.mkdirs() }
        RandomAccessFile(video, "rw").use { it.setLength(150L * 1024 * 1024) }
        // No room for even one copy of it: none is made.
        val a = attachments(vault = listOf(value), free = { 1_000 })
        val pick = AgentAttachments.Pending("demo.mp4", video.path, "video/mp4", video.length())
        val sent = assertIs<AttachResult.Sent>(a.blocks(where, all, listOf(pick), day).single())
        assertEquals("file:///workspace/projects/garden-app/media/demo.mp4", assertIs<AcpPromptBlock.Link>(sent.block).uri)
        assertEquals(video.path, sent.shown.path)
        assertTrue(!File(workspace.base, "projects/garden-app/attachments").exists())
        a.sent(listOf(pick), listOf(sent))
        assertTrue(video.exists())
        // Another chat's folder: a copy is made there, and the user's own file still stays.
        val elsewhere = ExternalWhere.Phone("projects/other")
        val notes = File(workspace.base, "projects/garden-app/notes.md").apply { writeText("hello\n") }
        val copied = assertIs<AttachResult.Sent>(attachments().blocks(elsewhere, all, listOf(AgentAttachments.Pending("notes.md", notes.path, "text/markdown", 6)), day).single())
        assertEquals("file:///workspace/projects/other/attachments/2026-12-16/notes.md", assertIs<AcpPromptBlock.Link>(copied.block).uri)
        a.sent(listOf(AgentAttachments.Pending("notes.md", notes.path, "text/markdown", 6)), listOf(copied))
        assertTrue(notes.exists())
        // The same checks as for a copy: a saved key in it, or a credential's name.
        notes.writeText("token: $value\n")
        val env = File(workspace.base, "projects/garden-app/.env").apply { writeText("A=1\n") }
        val refused = a.blocks(where, all, listOf(notes, env).map { AgentAttachments.Pending(it.name, it.path, "text/plain", it.length()) }, day)
        assertEquals(listOf(AttachResult.Failed("notes.md", AttachRefusal.SECRET), AttachResult.Failed(".env", AttachRefusal.SECRET)), refused)
    }

    @Test
    fun `in place means the session's folder on the phone, not a folder beside it, a computer or Locus's inbox`() {
        fun file(path: String) = File(workspace.base, path).apply { parentFile.mkdirs(); writeText("x") }
        val a = attachments()
        val app = ExternalWhere.Phone("projects/app")
        val inside = file("projects/app/src/a.kt")
        assertTrue(a.inPlace(app, inside))
        assertTrue(a.inPlace(ExternalWhere.Phone(""), inside))
        assertTrue(!a.inPlace(app, file("projects/app-2/a.kt")))
        assertTrue(!a.inPlace(ExternalWhere.Phone(""), file("inbox/a.kt")))
        assertTrue(!a.inPlace(ssh, inside))
        assertTrue(!a.inPlace(null, inside))
        // A link in the folder that leads out of it isn't in it.
        val link = File(workspace.base, "projects/app/out.kt").also { Files.createSymbolicLink(it.toPath(), File(workspace.base, "projects/app-2/a.kt").toPath()) }
        assertTrue(!a.inPlace(app, link))
    }

    /** Locus's copy in the workspace's inbox, where Linux can write, and Locus's private data beside the workspace. */
    private fun inboxCopy(name: String, bytes: ByteArray, mime: String): Pair<AgentAttachments.Pending, File> {
        val inbox = File(workspace.base, "inbox").apply { mkdirs() }
        val f = File(inbox, name).apply { writeBytes(bytes) }
        val private = File(tmp.root, "databases").apply { mkdirs() }
        return AgentAttachments.Pending(name, f.path, mime, f.length()) to private
    }

    @Test
    fun `an attachment is never read through a link at its name or a swapped inbox, and is read once`() = runBlocking<Unit> {
        val secret = "SECRET-ROW-0123456789"
        val (pick, private) = inboxCopy("build.log", "ok\n".toByteArray(), "text/plain")
        File(private, "build.log").writeText(secret)
        val ssh = ExternalWhere.Ssh("h1", "mac-mini", "/home/sam/app")
        dev.locus.core.data.ReadRace().use { race ->
            // Without a race: one open for probe, upload and all.
            val fs = FakeFs()
            assertIs<AttachResult.Sent>(attachments(fs).blocks(ssh, none, listOf(pick), day).single())
            assertEquals(1, race.opens)

            // The inbox swapped for a link to Locus's data at the open: refused, nothing uploaded or embedded.
            race.arm(File(workspace.base, "inbox"), private)
            val failing = FakeFs(failUploads = true)
            assertEquals(AttachResult.Failed("build.log", AttachRefusal.NO_ROUTE), attachments(failing).blocks(ssh, all, listOf(pick), day).single())
            assertTrue(race.raced)
            race.arm(File(workspace.base, "inbox"), private)
            val onPhone = attachments().blocks(ExternalWhere.Phone("projects/garden-app"), none, listOf(pick), day).single()
            assertEquals(AttachResult.Failed("build.log", AttachRefusal.NO_ROUTE), onPhone)
            assertTrue(File(workspace.base, "projects").walkTopDown().filter { it.isFile }.none { secret in it.readText() })
        }

        // A link at the name, leading out: the vault scan can't read it, so it can't go; sending it refuses too.
        val planted = File(workspace.base, "inbox/notes.md").also { Files.createSymbolicLink(it.toPath(), File(private, "build.log").toPath()) }
        val vault = attachments(vault = listOf("unrelated-value"))
        assertEquals(AttachRefusal.NO_ROUTE, vault.check(planted, "notes.md"))
        val linked = AgentAttachments.Pending("notes.md", planted.path, "text/markdown", 21)
        val fs = FakeFs()
        assertEquals(AttachResult.Failed("notes.md", AttachRefusal.NO_ROUTE), attachments(fs).blocks(ssh, all, listOf(linked), day).single())
        assertTrue(fs.uploads.isEmpty())
    }

    @Test
    fun `what is sent is scanned for vault values too, so a file changed since it was attached stays back`() = runBlocking<Unit> {
        val value = "sk-live-0123456789abcdef"
        val a = attachments(vault = listOf(value))
        val notes = picked("notes.md", "nothing secret\n".toByteArray(), "text/markdown")
        assertEquals(null, a.check(File(notes.path), notes.name))
        File(notes.path).writeText("token: $value\n")
        val fs = FakeFs()
        val ssh = ExternalWhere.Ssh("h1", "mac-mini", "/home/sam/app")
        assertEquals(AttachResult.Failed("notes.md", AttachRefusal.SECRET), attachments(fs, vault = listOf(value)).blocks(ssh, all, listOf(notes), day).single())
        assertTrue(fs.uploads.isEmpty())
    }

    @Test
    fun `a check stopped by the chat closing is stopped, not taken for an unreadable file`() {
        val a = AgentAttachments(workspace, remote = { _, _ -> error("no SSH here") }, vaultValues = { throw kotlinx.coroutines.CancellationException("closed") }, snapshots = snapshots)
        val notes = picked("notes.md", "hello\n".toByteArray(), "text/markdown")
        assertFailsWith<kotlinx.coroutines.CancellationException> { runBlocking { a.check(File(notes.path), notes.name) } }
    }

    @Test
    fun `with the saved keys unreadable no file goes, and the reason says so`() = runTest {
        val g = TestGraph(backgroundScope, vault = TestVault(open = false))
        val a = AgentAttachments(workspace, g.ssh, g.secrets, g.context)
        val notes = picked("notes.md", "nothing secret\n".toByteArray(), "text/markdown")
        val shot = picked("a.png", byteArrayOf(1, 2, 3), "image/png")
        assertEquals(AttachRefusal.KEYS_CLOSED, a.check(File(notes.path), notes.name))
        // What it can tell without the keys, it still says.
        assertEquals(AttachRefusal.SECRET, a.check(File(notes.path), "deploy.pem"))
        val where = ExternalWhere.Phone("projects/garden-app")
        val results = a.blocks(where, all, listOf(notes, shot, notes.copy(name = "deploy.pem")), day)
        assertEquals(
            listOf(
                AttachResult.Failed("notes.md", AttachRefusal.KEYS_CLOSED), AttachResult.Failed("a.png", AttachRefusal.KEYS_CLOSED),
                AttachResult.Failed("deploy.pem", AttachRefusal.SECRET),
            ),
            results,
        )
        assertTrue(!File(workspace.base, "projects/garden-app/attachments").exists())
        assertTrue(File(notes.path).exists())
    }

    @Test
    fun `with the saved keys open and none saved, a file goes as before`() = runTest {
        val g = TestGraph(backgroundScope, vault = TestVault(open = true))
        val a = AgentAttachments(workspace, g.ssh, g.secrets, g.context)
        val notes = picked("notes.md", "nothing secret\n".toByteArray(), "text/markdown")
        assertEquals(null, a.check(File(notes.path), notes.name))
        assertIs<AttachResult.Sent>(a.blocks(ExternalWhere.Phone("projects/garden-app"), all, listOf(notes), day).single())
    }

    @Test
    fun `a send stopped by the chat closing is stopped, not taken for unreadable keys`() {
        val a = AgentAttachments(workspace, remote = { _, _ -> error("no SSH here") }, vaultValues = { throw kotlinx.coroutines.CancellationException("closed") }, snapshots = snapshots)
        val notes = picked("notes.md", "hello\n".toByteArray(), "text/markdown")
        assertFailsWith<kotlinx.coroutines.CancellationException> { runBlocking { a.blocks(ExternalWhere.Phone("app"), all, listOf(notes), day) } }
    }

    /** Which way a file of each kind goes at [size], with a folder and without one. */
    private fun ways(size: Long): Map<String, Pair<AttachPlan, AttachPlan>> = listOf(
        "picture" to file("a.gif", "image/gif", size), "audio" to file("a.wav", "audio/wav", size),
        "text" to file("a.log", "text/plain", size, text = true), "other" to file("a.zip", "application/zip", size),
    ).associate { (kind, f) -> kind to (AttachPlanner.plan(f, all, canCopy = true) to AttachPlanner.plan(f, all, canCopy = false)) }

    @Test
    fun `up to 25 MB a picture or recording goes in the message, and anything larger goes as a copy, whatever its size`() {
        val inline = 25L * 1024 * 1024
        val stuck = AttachPlan.Refuse(AttachRefusal.NO_ROUTE)
        val linked = AttachPlan.Link to stuck
        for (size in listOf(inline - 1, inline)) {
            assertEquals(mapOf("picture" to (AttachPlan.Image to AttachPlan.Image), "audio" to (AttachPlan.Audio to AttachPlan.Audio), "text" to linked, "other" to linked), ways(size), "$size")
        }
        for (size in listOf(inline + 1, 4 * inline + 1, 4_000_000_000)) assertEquals(setOf(linked), ways(size).values.toSet(), "$size")
    }

    /** A file of [size] bytes with [text] at [at]; the rest are zeroes, so it takes no time to write. */
    private fun big(name: String, mime: String, size: Long, text: String = "", at: Long = 0): AgentAttachments.Pending {
        val f = File(tmp.newFolder(), name)
        RandomAccessFile(f, "rw").use { it.setLength(size); it.seek(at); it.write(text.toByteArray()) }
        return AgentAttachments.Pending(name, f.path, mime, size)
    }

    private fun sha(file: File) = java.security.MessageDigest.getInstance("SHA-256").also { d ->
        file.inputStream().use { input -> java.security.DigestInputStream(input, d).copyTo(OutputStream.nullOutputStream()) }
    }.digest().toHexString()

    private fun left() = snapshots.listFiles().orEmpty().toList()

    private val ssh = ExternalWhere.Ssh("h1", "mac-mini", "/home/sam/app")

    @Test
    fun `a 120 MB file goes in pieces, to the computer and to the phone's folder, and leaves no snapshot`() = runBlocking<Unit> {
        val video = big("video.mp4", "video/mp4", 120L * 1024 * 1024, "the end", at = 120L * 1024 * 1024 - 7)
        val hash = sha(File(video.path))
        val pieces = mutableListOf<Long>()
        val fs = FakeFs(onPiece = { pieces += it })
        assertIs<AttachResult.Sent>(attachments(fs, vault = listOf("unrelated-value")).blocks(ssh, all, listOf(video), day).single())
        assertEquals(listOf(hash), fs.hashes)
        assertTrue(pieces.size > 1000)
        assertEquals(emptyList(), left())
        assertIs<AttachResult.Sent>(attachments().blocks(ExternalWhere.Phone("app"), all, listOf(video), day).single())
        assertEquals(hash, sha(File(workspace.base, "app/attachments/2026-12-16/video.mp4")))
        assertEquals(emptyList(), left())
        // A picture too large for the message is a copy too; when that fails, nothing of it is read into the message.
        val gif = big("long.gif", "image/gif", AgentAttachments.MAX_INLINE + 1)
        assertIs<AcpPromptBlock.Link>(assertIs<AttachResult.Sent>(attachments(fs).blocks(ssh, all, listOf(gif), day).single()).block)
        val results = attachments(FakeFs(failUploads = true)).blocks(ssh, all, listOf(gif, video), day)
        assertEquals(listOf(AttachResult.Failed("long.gif", AttachRefusal.NO_ROUTE), AttachResult.Failed("video.mp4", AttachRefusal.NO_ROUTE)), results)
        assertEquals(emptyList(), left())
    }

    @Test
    fun `what was checked is what goes, though the file changes while it is uploaded`() = runBlocking<Unit> {
        val notes = picked("notes.md", "nothing secret\n".toByteArray(), "text/markdown")
        val hash = sha(File(notes.path))
        val fs = FakeFs(whileUploading = { File(notes.path).writeText("token: sk-live-0123456789abcdef\n") })
        assertIs<AttachResult.Sent>(attachments(fs, vault = listOf("sk-live-0123456789abcdef")).blocks(ssh, none, listOf(notes), day).single())
        assertEquals(listOf(hash), fs.hashes)
    }

    @Test
    fun `a key is found wherever it is cut by the pieces a large file is read in`() = runBlocking<Unit> {
        val value = "sk-live-0123456789abcdef"
        val piece = 64 * 1024L
        for (into in listOf(1, value.length / 2, value.length - 1)) {
            val fs = FakeFs()
            val log = big("run.bin", "application/octet-stream", 30L * 1024 * 1024, value, at = 400 * piece - into)
            assertEquals(AttachResult.Failed("run.bin", AttachRefusal.SECRET), attachments(fs, vault = listOf(value)).blocks(ssh, all, listOf(log), day).single())
            assertTrue(fs.uploads.isEmpty())
        }
        assertEquals(emptyList(), left())
    }

    @Test
    fun `a send stopped during the upload ends there, and leaves no snapshot`() = runBlocking<Unit> {
        val video = big("video.mp4", "video/mp4", 40L * 1024 * 1024)
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = FakeFs(onPiece = { started.complete(Unit); kotlinx.coroutines.awaitCancellation() })
        val names = mutableListOf<String>()
        val sending = launch { attachments(slow).blocks(ssh, all, listOf(video), day, onFile = { names += it }) }
        kotlinx.coroutines.withTimeout(30_000) { started.await() }
        assertEquals(1, left().size)
        assertEquals(listOf("video.mp4"), names)
        sending.cancelAndJoin()
        assertEquals(emptyList(), left())
        assertTrue(slow.hashes.isEmpty())
        assertTrue(File(video.path).exists())
    }

    @Test
    fun `a copy into the phone's folder that is stopped halfway doesn't stay there`() = runBlocking<Unit> {
        val part = File(picked("video.mp4", ByteArray(64), "video/mp4").path)
        val stopped = AttachSnapshot(part, 64, kotlinx.coroutines.Job().apply { cancel() })
        val folder = SessionFolder(workspace) { _, _ -> error("no SSH here") }
        assertFailsWith<kotlinx.coroutines.CancellationException> { folder.copy(ExternalWhere.Phone("app"), stopped, "video.mp4", day) }
        assertEquals(emptyList(), File(workspace.base, "app/attachments/2026-12-16").listFiles().orEmpty().toList())
    }

    @Test
    fun `without room for the copies a file isn't sent, and the reason says so`() = runBlocking<Unit> {
        val video = big("video.mp4", "video/mp4", 1_000)
        val where = ExternalWhere.Phone("app")
        // With little free, half of it is the most the copies may take (CopyRoom). Two on the phone: the snapshot and the copy in the session's folder. One over SSH.
        assertEquals(AttachResult.Failed("video.mp4", AttachRefusal.NO_SPACE), attachments(free = { 3_999 }).blocks(where, all, listOf(video), day).single())
        assertIs<AttachResult.Sent>(attachments(free = { 4_000 }).blocks(where, all, listOf(video), day).single())
        assertEquals(AttachResult.Failed("video.mp4", AttachRefusal.NO_SPACE), attachments(FakeFs(), free = { 1_999 }).blocks(ssh, all, listOf(video), day).single())
        assertIs<AttachResult.Sent>(attachments(FakeFs(), free = { 2_000 }).blocks(ssh, all, listOf(video), day).single())
        // One on the phone too for what goes inside the message; two again when the agent doesn't take it there.
        val voice = big("voice.wav", "audio/wav", 1_000)
        val shot = big("shot.png", "image/png", 1_000)
        for (inside in listOf(voice, shot)) {
            assertIs<AttachResult.Sent>(attachments(free = { 2_000 }).blocks(where, all, listOf(inside), day).single())
            assertEquals(AttachResult.Failed(inside.name, AttachRefusal.NO_SPACE), attachments(free = { 1_999 }).blocks(where, all, listOf(inside), day).single())
            assertEquals(AttachResult.Failed(inside.name, AttachRefusal.NO_SPACE), attachments(free = { 3_999 }).blocks(where, none, listOf(inside), day).single())
        }
        assertEquals(emptyList(), left())
    }

    @Test
    fun `a file that is let in has room to be sent, with those that wait before it`() = runBlocking<Unit> {
        val phone = ExternalWhere.Phone("app")
        val a = attachments()
        assertEquals(listOf(3_000L, 2_000L, 3_000L), listOf(phone, ssh, null).map { a.needs(it, emptyList(), 1_000) })
        // The larger of them as the snapshot, and on the phone each one's copy in the session's folder.
        assertEquals(10 + 1_000 + 1_010L, a.needs(phone, listOf(1_000), 10))
        assertEquals(10 + 1_000L, a.needs(ssh, listOf(1_000), 10))
        // With just that room when it's let in, it goes once Locus's copy has taken its part.
        val size = 1_000L
        val free = a.needs(phone, emptyList(), size) * 2
        assertIs<AttachResult.Sent>(attachments(free = { free - size }).blocks(phone, all, listOf(big("video.mp4", "video/mp4", size)), day).single())
    }

    @Test
    fun `what a process that ended while sending left in the cache goes with the next file`() = runBlocking<Unit> {
        File(snapshots, "file1.tmp").apply { parentFile.mkdirs() }.writeText("half a file")
        val a = attachments(FakeFs())
        val notes = picked("notes.md", "hello\n".toByteArray(), "text/markdown")
        assertIs<AttachResult.Sent>(a.blocks(ssh, all, listOf(notes), day).single())
        assertEquals(emptyList(), left())
        // The cache cleared since: the folder is made again.
        assertTrue(snapshots.deleteRecursively())
        assertIs<AttachResult.Sent>(a.blocks(ssh, all, listOf(notes), day).single())
    }

    @Test
    fun `text longer than the probe is still text when the probe ends midway through a character`() = runBlocking<Unit> {
        val words = "a" + "é".repeat(10_000)
        val pick = picked("notes", words.toByteArray(), "application/octet-stream")
        val sent = assertIs<AttachResult.Sent>(attachments(FakeFs(failUploads = true)).blocks(ssh, all, listOf(pick), day).single())
        assertEquals(words, assertIs<AcpPromptBlock.Resource>(sent.block).text)
    }

    @Test
    fun `the agent's audio capability is read from initialize`() {
        val info = AcpAgentInfo.parse(json("""{"protocolVersion":1,"agentCapabilities":{"promptCapabilities":{"image":true,"audio":true,"embeddedContext":false}}}"""))
        assertEquals(AttachCaps(image = true, audio = true, embedded = false), AttachCaps.of(info))
        assertEquals(AttachCaps(image = false, audio = false, embedded = false), AttachCaps.of(null))
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    /** A computer's files: [existing] names by folder, uploads recorded; [failUploads] refuses every write. */
    private class FakeFs(private val failUploads: Boolean = false, private val whileUploading: suspend () -> Unit = {}, private val onPiece: suspend (Long) -> Unit = {}) : RemoteFs {
        val hashes = mutableListOf<String>()
        val existing = mutableListOf<Pair<String, String>>()
        val uploads = mutableListOf<String>()

        override suspend fun list(dir: String) = existing.filter { it.first == dir }.map { RemoteEntry(it.second, RemoteEntry.Kind.FILE, RemoteStat(1, 1, false)) }
        override suspend fun stat(path: String): RemoteStat? = null
        override suspend fun upload(path: String, source: () -> InputStream, executable: Boolean): RemoteStat {
            if (failUploads) error("Permission denied")
            uploads += path
            whileUploading()
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            var size = 0L
            // In pieces, as SftpTransfer reads it.
            source().use { input ->
                val piece = ByteArray(32 * 1024)
                while (true) {
                    val n = input.read(piece)
                    if (n < 0) break
                    digest.update(piece, 0, n)
                    size += n
                    onPiece(size)
                }
            }
            hashes += digest.digest().toHexString()
            return RemoteStat(size, 1, false)
        }
        override suspend fun download(path: String, sink: OutputStream, maxBytes: Long) = 0L
        override suspend fun readFrom(path: String, offset: Long, maxBytes: Int) = ByteArray(0)
        override suspend fun mkdirs(path: String) = Unit
        override suspend fun remove(path: String) = Unit
    }
}
