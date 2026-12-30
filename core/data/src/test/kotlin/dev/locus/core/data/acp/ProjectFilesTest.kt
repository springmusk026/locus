package dev.locus.core.data.acp

import dev.locus.core.agent.tools.ChangeRecorder
import dev.locus.core.agent.tools.FileChange
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.model.JvmNoFollowOpener
import dev.locus.core.model.NoFollowFiles
import dev.locus.core.model.NoFollowOpener
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** fs/read_text_file and fs/write_text_file for an agent on the phone: confined to the session's folder, writes tracked. */
class ProjectFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val recorded = mutableListOf<FileChange>()
    private fun files(): Pair<ProjectFiles, File> {
        val base = tmp.newFolder("workspace")
        val ws = Workspace(base, tmp.newFolder("trash"))
        ws.origins.of("") // Its record of files from outside is made on first use, apart from the writes tested here.
        return ProjectFiles(ws, ChangeRecorder { recorded += it }) to base
    }

    private val cwd = "/workspace/projects/app"

    @Test
    fun `paths outside the session's folder are refused`() {
        assertEquals("src/a.kt", ProjectFiles.relative(cwd, "/workspace/projects/app/src/a.kt"))
        assertNull(ProjectFiles.relative(cwd, "/workspace/projects/other/a.kt"))
        assertNull(ProjectFiles.relative(cwd, "/workspace/projects/app/../other/a.kt"))
        assertNull(ProjectFiles.relative(cwd, "/workspace/projects/app"))
        assertNull(ProjectFiles.relative(cwd, "src/a.kt"))
        assertNull(ProjectFiles.relative(cwd, "/workspace/projects/appx/a.kt"))
        assertNull(ProjectFiles.relative(cwd, "/etc/passwd"))
        assertNull(ProjectFiles.relative("/root", "/root/a"))
        assertEquals("a.txt", ProjectFiles.relative("/workspace", "/workspace/a.txt"))
    }

    @Test
    fun `a write keeps the old version, is recorded for the turn and reads back`() = runTest {
        val (f, base) = files()
        File(base, "projects/app/src").mkdirs()
        File(base, "projects/app/src/a.kt").writeText("old\n")
        f.write("c1", cwd, "$cwd/src/a.kt", "new\n", "u0", "w1")
        f.write("c1", cwd, "$cwd/src/b.kt", "fresh\n", "u0", "w2")
        assertEquals("new\n", File(base, "projects/app/src/a.kt").readText())
        assertEquals(2, recorded.size)
        assertEquals("projects/app/src/a.kt", recorded[0].path)
        assertEquals("c1", recorded[0].owner.conversationId)
        assertEquals("u0", recorded[0].owner.turnId)
        assertTrue(recorded[0].existedBefore)
        assertNotNull(recorded[0].beforeTrashId)
        assertFalse(recorded[1].existedBefore)
        assertEquals(ProjectFiles.TOOL_NAME, recorded[1].toolName)
        assertEquals("new", f.read("c1", cwd, "$cwd/src/a.kt", line = 1, limit = 1))
    }

    @Test
    fun `reads and writes outside the folder, into git or locus, or through a link are refused`() = runTest {
        val (f, base) = files()
        File(base, "projects/app").mkdirs()
        File(base, "secret.txt").writeText("s")
        assertFailsWith<AcpException> { f.read("c1", cwd, "/workspace/secret.txt", null, null) }
        assertFailsWith<AcpException> { f.write("c1", cwd, "$cwd/.git/hooks/pre-commit", "x", "u0", "w") }
        assertFailsWith<AcpException> { f.read("c1", cwd, "$cwd/.locus/state", null, null) }
        Files.createSymbolicLink(File(base, "projects/app/out").toPath(), tmp.newFolder("elsewhere").toPath())
        assertFailsWith<AcpException> { f.write("c1", cwd, "$cwd/out/x.txt", "x", "u0", "w") }
        assertTrue(recorded.isEmpty())
    }

    @Test
    fun `text that isn't UTF-8 isn't written back with its characters lost`() = runTest {
        val (f, base) = files()
        val latin = "Caf\u00e9\n".toByteArray(Charsets.ISO_8859_1)
        val menu = File(base, "projects/app/menu.txt").apply { parentFile.mkdirs(); writeBytes(latin) }
        val shown = f.read("c1", cwd, "$cwd/menu.txt", null, null)
        val refused = assertFailsWith<AcpException> { f.write("c1", cwd, "$cwd/menu.txt", shown + "Tea\n", "u0", "w") }
        assertTrue("isn't UTF-8" in refused.message.orEmpty(), refused.message)
        assertTrue(latin.contentEquals(menu.readBytes()) && recorded.isEmpty())
        f.write("c1", cwd, "$cwd/menu.txt", "Tea\n", "u0", "w")
        assertEquals("Tea\n", menu.readText())
    }

    @Test
    fun `a write that fails puts the old version back, or records it`() = runTest {
        val (f, base) = files()
        val file = File(base, "projects/app/a.kt").apply { parentFile.mkdirs(); writeText("old version") }
        val opener = NoFollowFiles.opener
        try {
            fullDisk(times = 1)
            assertFailsWith<AcpException> { f.write("c1", cwd, "$cwd/a.kt", "new", "u0", "w1") }
            assertEquals("old version", file.readText())
            assertTrue(recorded.isEmpty())
            fullDisk(times = 2)
            val error = assertFailsWith<AcpException> { f.write("c1", cwd, "$cwd/a.kt", "new", "u0", "w2") }
            assertTrue("workspace trash" in error.message.orEmpty(), error.message)
        } finally {
            NoFollowFiles.opener = opener
        }
        val change = recorded.single()
        assertEquals(Triple("projects/app/a.kt", true, "w2"), Triple(change.path, change.existedBefore, change.callId))
        assertNotNull(change.beforeTrashId)
    }

    /** The next [times] writes stop half-way, as on a full disk. */
    private fun fullDisk(times: Int) {
        var left = times
        NoFollowFiles.opener = object : NoFollowOpener by JvmNoFollowOpener {
            override fun open(path: java.nio.file.Path, create: Boolean): NoFollowOpener.Opened {
                val inner = JvmNoFollowOpener.open(path, create)
                if (left-- <= 0) return inner
                return object : NoFollowOpener.Opened by inner {
                    override fun replaceContent(bytes: ByteArray) {
                        inner.replaceContent(bytes.copyOf(bytes.size / 2))
                        throw java.io.IOException("No space left on device")
                    }

                    override fun stream() = throw java.io.IOException("No space left on device")
                }
            }
        }
    }

    @Test
    fun `files that steer the agent or the project's tooling ask first`() {
        val (f, _) = files()
        assertTrue(f.asksFirst(cwd, "$cwd/.claude/settings.json"))
        assertTrue(f.asksFirst(cwd, "$cwd/.mcp.json"))
        assertTrue(f.asksFirst(cwd, "$cwd/sub/AGENTS.md"))
        assertTrue(f.asksFirst(cwd, "$cwd/.github/workflows/ci.yml"))
        assertFalse(f.asksFirst(cwd, "$cwd/src/main.kt"))
    }
}
