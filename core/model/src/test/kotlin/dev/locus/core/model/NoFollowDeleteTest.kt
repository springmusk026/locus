package dev.locus.core.model

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [NoFollowDelete] deletes a tree in a folder Linux can write without ever leaving it through a link. Where the JDK has
 * no `SecureDirectoryStream` (macOS; Linux JDKs and Android have one), it deletes nothing, and these tests check that.
 */
class NoFollowDeleteTest {
    private val base: File = Files.createTempDirectory("nofollowdelete").toFile()

    /** Locus's own folder Linux can't name (`files/`), with the workspace in it. */
    private val files = File(base, "files").apply { mkdirs() }
    private val workspace = File(files, "workspace").apply { mkdirs() }

    /** Stands in for Locus's private data. */
    private val private = File(base, "private/linux").apply { mkdirs() }
    private val secret = File(private, "secret.db").apply { writeText("chats") }

    @AfterTest
    fun cleanup() {
        FileTrees.delete(base)
    }

    private fun link(at: File, to: File) {
        at.parentFile.mkdirs()
        Files.createSymbolicLink(at.toPath(), to.toPath())
    }

    private val copies = listOf("workspace", "inbox", "agents", "c1", "linux")

    /** Whether this platform's folders can be worked on relative to an open one. */
    private val secure = Files.newDirectoryStream(base.toPath()).use { it is java.nio.file.SecureDirectoryStream<*> }

    @Test
    fun `a tree is deleted, links in it removed themselves and never followed`() {
        val linux = File(workspace, "inbox/agents/c1/linux")
        File(linux, "1a2b/p.jpg").apply { parentFile.mkdirs(); writeText("jpeg") }
        File(linux, "deep/er/still").mkdirs()
        link(File(linux, "to-file"), secret)
        link(File(linux, "to-folder"), private)
        val sent = File(workspace, "inbox/agents/c1/chart.png").apply { writeText("png") }

        assertEquals(secure, NoFollowDelete.deleteBelow(files, copies))

        assertEquals(!secure, Files.exists(linux.toPath(), LinkOption.NOFOLLOW_LINKS))
        if (!secure) assertTrue(File(linux, "1a2b/p.jpg").isFile, "without a SecureDirectoryStream nothing is deleted")
        assertTrue(sent.isFile, "only the named folder goes")
        assertTrue(secret.isFile, "a link's target stays")
    }

    @Test
    fun `a link on the way stops the delete, and nothing behind it is touched`() {
        // Linux replaced the chat's folder with a link to Locus's private data, which has a linux/ of its own.
        link(File(workspace, "inbox/agents/c1"), private.parentFile)

        assertFalse(NoFollowDelete.deleteBelow(files, copies))

        assertTrue(secret.isFile)
        assertTrue(Files.isSymbolicLink(File(workspace, "inbox/agents/c1").toPath()))
    }

    @Test
    fun `the folder itself as a link is removed as a link`() {
        link(File(workspace, "inbox/agents/c1/linux"), private)
        assertEquals(secure, NoFollowDelete.deleteBelow(files, copies))
        assertEquals(!secure, Files.exists(File(workspace, "inbox/agents/c1/linux").toPath(), LinkOption.NOFOLLOW_LINKS))
        assertTrue(secret.isFile)
    }

    @Test
    fun `nothing there is already deleted`() {
        assertEquals(secure, NoFollowDelete.deleteBelow(files, copies))
        assertTrue(NoFollowDelete.deleteBelow(File(base, "missing"), copies))
    }
}
