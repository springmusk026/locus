package dev.locus.core.data.acp

import dev.locus.core.model.AppSettings
import dev.locus.core.model.CustomAgent
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The copies of Linux files Locus made for an agent chat go with the chat (docs/design/external-agents.md). */
class AgentChatLinuxCopiesTest {
    private val agent = CustomAgent("fake-agent", "Fake", "fake-acp")

    /**
     * Whether this JDK has `SecureDirectoryStream`, which the copies are deleted with ([dev.locus.core.model.NoFollowDelete]):
     * Linux JDKs and Android do; macOS's doesn't, and there nothing is deleted.
     */
    private val secure = java.nio.file.Files.newDirectoryStream(java.nio.file.Paths.get(System.getProperty("java.io.tmpdir")))
        .use { it is java.nio.file.SecureDirectoryStream<*> }

    /** A copy as [AgentFileResolver] makes one: `inbox/agents/<chat>/linux/<hash>/<name>`. */
    private fun TestGraph.copy(chatId: String): File =
        File(workspace.base, "${WorkspaceMediaSink.linuxCopies(chatId)}/1a2b3c/p.jpg").apply { parentFile?.mkdirs(); writeText("jpeg") }

    @Test
    fun `deleting a chat removes its Linux copies and leaves other chats' copies`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(customAgents = listOf(agent)))
        g.externalAgents.launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope) }
        val gone = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val kept = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val goneCopy = g.copy(gone)
        val keptCopy = g.copy(kept)
        // What the agent sent is saved next to the copies, and isn't one of them.
        val sent = File(g.workspace.base, "${WorkspaceMediaSink.chatFolder(gone)}/chart.png").apply { writeText("png") }

        g.externalAgents.delete(gone)

        assertEquals(!secure, File(g.workspace.base, WorkspaceMediaSink.linuxCopies(gone)).exists(), "the chat's copies folder is gone")
        assertEquals(!secure, goneCopy.exists())
        assertTrue(keptCopy.isFile, "another chat's copy stays")
        assertTrue(sent.isFile, "a file the agent sent stays")
    }

    @Test
    fun `the sweep removes only linux folders of chats that no longer exist`() = runTest {
        val root = kotlin.io.path.createTempDirectory("sweep").toFile()
        try {
            val ws = dev.locus.core.agent.tools.Workspace(File(root, "files/workspace"), File(root, "files/trash"))
            val resolver = AgentFileResolver(ws, LinuxPaths(File(root, "files/linux/alpine"), ws.base, File(root, "files/linux/tmp")))
            val gone = "0b6a4f1e-2c3d-4e5f-8a9b-0c1d2e3f4a5b"
            val alive = "1c7b5a2f-3d4e-4f60-9b0c-1d2e3f4a5b6c"
            fun file(path: String) = File(ws.base, path).apply { parentFile?.mkdirs(); writeText(path) }
            val goneCopy = file("inbox/agents/$gone/linux/1a2b/p.jpg")
            val goneSent = file("inbox/agents/$gone/chart.png")
            val aliveCopy = file("inbox/agents/$alive/linux/1a2b/p.jpg")
            val aliveSignIn = file("inbox/agents/$alive/linux/3c4d/auth.json")
            // Not a chat's folder, whatever is in it.
            val other = file("inbox/agents/notes/linux/keep.txt")
            // A gone chat's folder that Linux replaced with a link to somewhere else holding a linux/ folder.
            val outside = File(root, "elsewhere/linux/secret.txt").apply { parentFile.mkdirs(); writeText("secret") }
            val linked = "2d8c6b3a-4e5f-4061-8c1d-2e3f4a5b6c7d"
            java.nio.file.Files.createSymbolicLink(File(ws.base, "inbox/agents/$linked").toPath(), outside.parentFile.parentFile.toPath())
            val asked = mutableListOf<String>()

            resolver.sweep { id -> asked += id; id == alive }

            assertEquals(!secure, goneCopy.exists())
            assertEquals(!secure, File(ws.base, "inbox/agents/$gone/linux").exists())
            assertTrue(goneSent.isFile, "what the agent sent stays")
            assertTrue(aliveCopy.isFile, "a chat that exists keeps its copies")
            assertEquals(!secure, aliveSignIn.exists(), "except of a sign-in file")
            assertTrue(other.isFile, "a folder that isn't named by a chat id is never touched")
            assertTrue(outside.isFile, "a linked folder is never followed")
            assertEquals(setOf(gone, alive, linked), asked.toSet())

            // Again: nothing more to do, nothing else goes.
            resolver.sweep { id -> id == alive }
            assertTrue(goneSent.isFile && aliveCopy.isFile && other.isFile && outside.isFile)
        } finally {
            dev.locus.core.model.FileTrees.delete(root)
        }
    }
}
