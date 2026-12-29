package dev.locus.core.data.acp

import dev.locus.core.agent.tools.Workspace
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Files and pictures from an agent: the content blocks, Markdown that names local files, and where those paths really are. */
class ExternalMediaTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun update(json: String) = AcpUpdate.parse(Json.parseToJsonElement(json).jsonObject)

    private val png = Base64.getEncoder().encodeToString(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()))

    @Test
    fun `an image in the reply is a file with its bytes, not the text image`() {
        val u = update("""{"sessionUpdate":"agent_message_chunk","messageId":"m1","content":{"type":"image","data":"$png","mimeType":"image/png","uri":"file:///root/shot.png"}}""")
        val file = assertIs<AcpUpdate.AgentFile>(u).file
        assertEquals("shot.png", file.name)
        assertEquals("image/png", file.mimeType)
        assertTrue(file.inline && file.image)
        assertEquals("m1", u.messageId)
    }

    @Test
    fun `a resource link to a local file is a file there, one to a web page stays a link in the text`() {
        val local = assertIs<AcpUpdate.AgentFile>(update("""{"sessionUpdate":"agent_message_chunk","content":{"type":"resource_link","uri":"file:///root/.gemini/antigravity-cli/brain/x/red%20panda.jpg","name":"red panda.jpg","size":2048}}""")).file
        assertEquals("/root/.gemini/antigravity-cli/brain/x/red panda.jpg", local.path)
        assertEquals("image/jpeg", local.mimeType)
        assertEquals(2048, local.size)
        assertFalse(local.stored || local.inline)
        val web = assertIs<AcpUpdate.AgentText>(update("""{"sessionUpdate":"agent_message_chunk","content":{"type":"resource_link","uri":"https://example.com/a","name":"a","title":"The page"}}"""))
        assertEquals("[The page](https://example.com/a)", web.text)
    }

    @Test
    fun `embedded resources become files, blob or text, and tool calls carry them too`() {
        val blob = assertIs<AcpUpdate.AgentFile>(update("""{"sessionUpdate":"agent_message_chunk","content":{"type":"resource","resource":{"uri":"file:///workspace/out.pdf","mimeType":"application/pdf","blob":"JVBERi0="}}}""")).file
        assertEquals("out.pdf", blob.name)
        assertEquals("JVBERi0=", blob.data)
        val call = assertIs<AcpUpdate.ToolCall>(
            update("""{"sessionUpdate":"tool_call","toolCallId":"t","title":"Render","content":[{"type":"content","content":{"type":"image","data":"$png","mimeType":"image/png"}},{"type":"content","content":{"type":"text","text":"done"}}]}"""),
        ).call
        val file = assertIs<AcpToolContent.File>(call.content[0]).file
        assertEquals("image.png", file.name)
        assertEquals(AcpToolContent.Text("done"), call.content[1])
        // Text and thoughts with a picture still read as before.
        assertEquals("[image]", (update("""{"sessionUpdate":"agent_thought_chunk","content":{"type":"image","data":"$png","mimeType":"image/png"}}""") as AcpUpdate.Thought).text)
    }

    @Test
    fun `the transcript keeps paths, never the bytes`() {
        val inline = ExternalFile("a.png", "image/png", path = "", stored = false, data = png.repeat(100))
        val t = ExternalTranscript().apply(AcpUpdate.AgentText("Here it is", "m")).apply(AcpUpdate.AgentFile(inline, "m"))
        val agent = t.items.single() as ExternalItem.Agent
        assertEquals("Here it is", agent.text)
        assertNull(agent.files.single().data)
        assertFalse(png in t.encode())
        val saved = ExternalFile("a.png", "image/png", path = "inbox/agents/c1/a.png", stored = true, size = 4)
        val back = ExternalTranscript.decode(ExternalTranscript().apply(AcpUpdate.AgentFile(saved, null)).encode())
        assertEquals(saved, (back.items.single() as ExternalItem.Agent).files.single())
    }

    @Test
    fun `inline bytes are saved under the chat's inbox, and too large ones aren't`() {
        val ws = Workspace(tmp.newFolder("workspace"), tmp.newFolder("trash"))
        val sink = WorkspaceMediaSink(ws, maxBytes = 1024)
        val saved = sink.save("chat-1", ExternalFile("../../evil.png", "image/png", "", stored = false, data = png))
        assertTrue(saved.stored)
        assertTrue(saved.path.startsWith("inbox/agents/chat-1/"), saved.path)
        assertEquals(4, File(ws.base, saved.path).length())
        val again = sink.save("chat-1", ExternalFile("../../evil.png", "image/png", "", stored = false, data = png))
        assertTrue(again.path != saved.path)
        val text = sink.save("chat-1", ExternalFile("notes.md", "text/markdown", "", stored = false, text = "# Hi"))
        assertEquals("# Hi", File(ws.base, text.path).readText())
        // Known as the agent's in every later chat (docs/design/taint.md, "Files from outside").
        listOf(saved.path, text.path).forEach { assertEquals("a file sent by a coding agent", ws.origins.of(it)?.label) }
        val big = sink.save("chat-1", ExternalFile("big.bin", "application/octet-stream", "", stored = false, data = Base64.getEncoder().encodeToString(ByteArray(4096))))
        assertFalse(big.stored)
        assertNull(big.data)
    }

    @Test
    fun `markdown that names local files gives file cards instead of a blank picture or dead link`() {
        val reply = "Here's red-panda-dev.jpg:\n\n![red panda](/root/.gemini/antigravity-cli/brain/1f2e/red-panda-dev.jpg)\n\n" +
            "Full report: [report.pdf](file:///workspace/app/report.pdf). See [docs](https://example.com) and `![x](/root/code.png)`.\n" +
            "```\n![in code](/root/fenced.png)\n```"
        val out = LocalFileRefs.extract(reply)
        assertEquals(
            listOf(
                LocalFileRefs.Ref("/root/.gemini/antigravity-cli/brain/1f2e/red-panda-dev.jpg", "red panda", image = true),
                LocalFileRefs.Ref("/workspace/app/report.pdf", "report.pdf", image = false),
            ),
            out.refs,
        )
        assertFalse("brain/1f2e" in out.text)
        assertTrue("Full report: report.pdf." in out.text)
        assertTrue("[docs](https://example.com)" in out.text)
        assertTrue("`![x](/root/code.png)`" in out.text)
        assertTrue("![in code](/root/fenced.png)" in out.text)
        assertEquals("/root/a b.png", LocalFileRefs.extract("![](<~/a b.png>)").refs.single().path)
        assertEquals(emptyList(), LocalFileRefs.extract("[rel](docs/a.md) [anchor](#x) [host](file://server/x)").refs)
    }

    @Test
    fun `extracting never touches fenced code or text without local files`() {
        // A fence with blank lines and indentation, and a reply that has a `[` but names no local file.
        val code = "```kotlin\nfun a() {\n\n\n\n    val x = list[0]\n}\n```"
        val plain = "    indented first line\n\n\n\nSee [docs](https://example.com).\n\n"
        assertEquals(plain, LocalFileRefs.extract(plain).text)
        val withRef = "Look at [a.kt](/root/a.kt).\n\n$code\n"
        val out = LocalFileRefs.extract(withRef)
        assertTrue(code in out.text, out.text)
        assertEquals(listOf("/root/a.kt"), out.refs.map { it.path })
        // A picture taken out leaves no run of blank lines behind, outside the fence.
        assertEquals("Before\n\nAfter", LocalFileRefs.extract("Before\n\n![p](/root/p.png)\n\nAfter").text)
    }

    @Test
    fun `Linux paths map into the system folder, the workspace and tmp, and never outside`() {
        val rootfs = tmp.newFolder("linux", "alpine")
        val ws = tmp.newFolder("ws")
        val linuxTmp = tmp.newFolder("linux", "tmp")
        File(rootfs, "root/.gemini").mkdirs()
        File(rootfs, "root/.gemini/a.jpg").writeText("x")
        File(ws, "app").mkdirs()
        File(ws, "app/r.pdf").writeText("x")
        File(linuxTmp, "t.txt").writeText("x")
        val secret = tmp.newFile("secret.txt").apply { writeText("s") }
        val paths = LinuxPaths(rootfs, ws, linuxTmp)
        assertEquals(File(rootfs, "root/.gemini/a.jpg").canonicalFile, paths.resolve("/root/.gemini/a.jpg"))
        assertEquals(File(rootfs, "root/.gemini/a.jpg").canonicalFile, paths.resolve("~/.gemini/a.jpg"))
        assertEquals(File(ws, "app/r.pdf").canonicalFile, paths.resolve("file:///workspace/app/r.pdf"))
        assertEquals(File(linuxTmp, "t.txt").canonicalFile, paths.resolve("/tmp/t.txt"))
        // Climbing out with .., relative paths, and links pointing out are all refused.
        assertNull(paths.resolve("/root/../../secret.txt"))
        assertNull(paths.resolve("/workspace/../alpine/root/.gemini/a.jpg"))
        assertNull(paths.resolve("file:///root/%2E%2E/%2E%2E/secret.txt"))
        assertNull(paths.resolve("root/.gemini/a.jpg"))
        Files.createSymbolicLink(File(rootfs, "root/out").toPath(), secret.toPath())
        assertNull(paths.resolve("/root/out"))
        Files.createSymbolicLink(File(ws, "app/out").toPath(), secret.toPath())
        assertNull(paths.resolve("/workspace/app/out"))
    }

    @Test
    fun `a file is shown ready, missing, or as on the SSH machine, and Linux files are copied into the inbox`() {
        val root = tmp.newFolder("files")
        val ws = Workspace(File(root, "workspace"), File(root, "trash"))
        val rootfs = File(root, "linux/alpine").apply { mkdirs() }
        File(rootfs, "root").mkdirs()
        File(rootfs, "root/p.jpg").writeText("jpeg")
        val resolver = AgentFileResolver(ws, LinuxPaths(rootfs, ws.base, File(root, "linux/tmp")))
        val ready = assertIs<ExternalFileView.Ready>(resolver.resolve("c1", "/root/p.jpg", "p.jpg", null, stored = false, onPhone = true))
        assertEquals("image/jpeg", ready.mimeType)
        assertTrue(ready.storedPath.startsWith("inbox/agents/c1/linux/"), ready.storedPath)
        assertEquals("a file sent by a coding agent", ws.origins.of(ready.storedPath)?.label)
        assertEquals("jpeg", File(ready.absolutePath).readText())
        assertIs<ExternalFileView.Missing>(resolver.resolve("c1", "/root/gone.jpg", "gone.jpg", null, stored = false, onPhone = true))
        assertIs<ExternalFileView.Missing>(resolver.resolve("c1", "/root/../../../etc/passwd", "passwd", null, stored = false, onPhone = true))
        assertIs<ExternalFileView.Remote>(resolver.resolve("c1", "/home/me/p.jpg", "p.jpg", null, stored = false, onPhone = false))
        assertIs<ExternalFileView.Missing>(resolver.resolve("c1", ExternalFile("x.png", "image/png", "", stored = true), onPhone = true))
        File(ws.base, "app").mkdirs()
        File(ws.base, "app/a.txt").writeText("a")
        val inWorkspace = assertIs<ExternalFileView.Ready>(resolver.resolve("c1", "/workspace/app/a.txt", "a.txt", null, stored = false, onPhone = true))
        assertEquals("app/a.txt", inWorkspace.storedPath)
        assertNotNull(inWorkspace)
    }

    @Test
    fun `a key or sign-in file is never copied, whatever names it`() {
        val root = tmp.newFolder("files")
        val ws = Workspace(File(root, "workspace"), File(root, "trash"))
        val rootfs = File(root, "linux/alpine")
        fun file(path: String) = File(rootfs, path.drop(1)).apply { parentFile?.mkdirs(); writeText("fake") }
        val resolver = AgentFileResolver(ws, LinuxPaths(rootfs, ws.base, File(root, "linux/tmp")))
        fun view(path: String) = resolver.resolve("c1", path, path.substringAfterLast('/'), null, stored = false, onPhone = true)
        listOf(
            "/root/.claude/.credentials.json", "/root/.codex/auth.json", "/root/.local/share/opencode/auth.json", "/root/.gemini/oauth_creds.json",
            "/root/.gemini/antigravity-cli/antigravity-oauth-token", "/root/.copilot/config.json", "/root/.local/share/kiro-cli/data.sqlite3",
            "/root/.ssh/config", "/root/x/id_ed25519", "/root/x/.env",
        ).forEach { path ->
            file(path)
            assertIs<ExternalFileView.Missing>(view(path), path)
        }
        // Through a link with another name.
        Files.createSymbolicLink(File(rootfs, "root/notes.txt").toPath(), File(rootfs, "root/.codex/auth.json").toPath())
        assertIs<ExternalFileView.Missing>(view("/root/notes.txt"))
        assertTrue(!File(ws.base, "inbox").exists(), "nothing was copied")
        // Ordinary files still show, an agent's own folder included.
        listOf("/root/app/config.json", "/root/.codex/chart.png", "/root/.gemini/antigravity-cli/brain/1/p.png").forEach { path ->
            file(path)
            assertIs<ExternalFileView.Ready>(view(path), path)
        }
    }
}
