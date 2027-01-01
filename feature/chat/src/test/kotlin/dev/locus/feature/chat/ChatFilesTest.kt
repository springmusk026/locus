package dev.locus.feature.chat

import dev.locus.core.data.acp.ExternalFile
import dev.locus.core.data.acp.ExternalFileView
import dev.locus.core.data.acp.LocalFileRefs
import dev.locus.feature.chat.agents.chatFileOf
import dev.locus.feature.chat.agents.fileKey
import dev.locus.feature.chat.agents.replyFiles
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A reply's files as one list (docs/design/unified-agent-chats.md, "Files in a reply"): grouping, order, once each, folding. */
class ChatFilesTest {

    private fun ready(key: String, path: String, size: Long = 10) =
        ChatFile(key, path.substringAfterLast('/'), path, ChatFile.Status.READY, SentFileInfo(path.substringAfterLast('/'), size, "/w/$path", "text/plain", path))

    private fun files(n: Int) = (1..n).map { ready("k$it", "src/f$it.kt") }

    @Test
    fun `up to four files all show, more fold to the first three`() {
        assertEquals(1, shownFiles(files(1), expanded = false).size)
        assertEquals(3, shownFiles(files(3), expanded = false).size)
        // "Show all 4 files" in place of the fourth would save nothing.
        assertEquals(4, shownFiles(files(4), expanded = false).size)
        assertFalse(collapsible(4))
        assertEquals(listOf("k1", "k2", "k3"), shownFiles(files(6), expanded = false).map { it.key })
        assertTrue(collapsible(5))
        assertEquals(6, shownFiles(files(6), expanded = true).size)
    }

    @Test
    fun `the same file twice shows once, the first one, in the order they came`() {
        val a = ready("stored:inbox/a.png", "inbox/a.png")
        val b = ready("agent:/workspace/src/b.kt", "src/b.kt")
        // The same file on the phone reached another way (named in the text after it was sent).
        val sameAsA = ready("agent:/workspace/inbox/a.png", "inbox/a.png")
        val missing = ChatFile("agent:/root/x.md", "x.md", "/root/x.md", ChatFile.Status.MISSING)
        val out = distinctFiles(listOf(a, b, a, sameAsA, missing, missing))
        assertEquals(listOf(a.key, b.key, missing.key), out.map { it.key })
    }

    @Test
    fun `the folder is short, never the whole path`() {
        assertEquals("…/data/backup", shortFolder("dayledger/app/src/main/kotlin/com/dayledger/app/core/data/backup/BackupValidation.kt"))
        assertEquals("…/data/backup", shortFolder("/workspace/dayledger/app/src/main/kotlin/core/data/backup/RestorePlan.kt"))
        assertEquals("dayledger", shortFolder("dayledger/gradle.properties"))
        assertEquals("dayledger", shortFolder("/workspace/dayledger/gradle.properties"))
        assertEquals("/root", shortFolder("/root/draft.md"))
        assertEquals("…/brain/1f2e", shortFolder("/root/.gemini/antigravity-cli/brain/1f2e/panda.png"))
        assertNull(shortFolder("report.md"))
        assertNull(shortFolder("/workspace/report.md"))
        assertEquals("garden-app/src/checkout", wholeFolder("/workspace/garden-app/src/checkout/payment.ts"))
        assertEquals("/root/.gemini/brain", wholeFolder("/root/.gemini/brain/panda.png"))
        assertNull(wholeFolder("report.md"))
    }

    @Test
    fun `a turn's sent files become one row of their own after its work`() {
        val items = listOf(
            ChatItem.User("u1", "Make the report"),
            ChatItem.ToolCall("a1:c1", "write_file", "{}", null),
            ChatItem.Assistant("a1", "Here it is."),
            ChatItem.SentFile("a1:c2", "out/report.pdf", "The report"),
            ChatItem.SentFile("a1:c3", "out/data.csv", null),
            ChatItem.User("u2", "Thanks"),
        )
        val rows = groupSteps(items)
        val files = rows.filterIsInstance<TranscriptRow.Files>().single()
        assertEquals(listOf("a1:c2", "a1:c3"), files.files.map { it.key })
        assertEquals("files:a1:c2", files.key)
        assertTrue(files.containsKey("a1:c3"))
        assertEquals(listOf(TranscriptRow.Single::class, TranscriptRow.Steps::class, TranscriptRow.Single::class, TranscriptRow.Files::class, TranscriptRow.Single::class), rows.map { it::class })
    }

    @Test
    fun `a sent file that's gone keeps its name, path and note`() {
        val gone = ChatItem.SentFile("f", "notes/old-plan.md", "The plan").asChatFile()
        assertEquals("old-plan.md", gone.name)
        assertEquals("notes/old-plan.md", gone.path)
        assertEquals(ChatFile.Status.GONE, gone.status)
        assertFalse(gone.ready)
        assertEquals("The plan", gone.note)
        val there = ChatItem.SentFile("f", "notes/plan.md", null, SentFileInfo("plan.md", 4, "/w/projects/p/notes/plan.md", "text/markdown", "projects/p/notes/plan.md")).asChatFile()
        assertTrue(there.ready)
        assertEquals("projects/p/notes/plan.md", there.path)
    }

    @Test
    fun `an agent's files come sent first, then named, once each, with what it changed marked`() {
        val sent = ExternalFile("chart.png", "image/png", "inbox/agents/c1/chart.png", stored = true, size = 7)
        val named = listOf(
            LocalFileRefs.Ref("/workspace/app/src/Backup.kt", "Backup.kt", image = false),
            // The picture it sent, also linked in its text: the same name and size.
            LocalFileRefs.Ref("/root/chart.png", "chart.png", image = true),
            LocalFileRefs.Ref("/root/draft.md", "draft.md", image = false),
            LocalFileRefs.Ref("/workspace/app/README.md", "README.md", image = false),
        )
        val views = mapOf(
            fileKey(sent) to ExternalFileView.Ready("chart.png", 7, "/w/inbox/agents/c1/chart.png", "image/png", "inbox/agents/c1/chart.png"),
            "agent:/workspace/app/src/Backup.kt" to ExternalFileView.Ready("Backup.kt", 40, "/w/app/src/Backup.kt", "text/plain", "app/src/Backup.kt"),
            "agent:/root/chart.png" to ExternalFileView.Ready("chart.png", 7, "/w/inbox/agents/c1/linux/1/chart.png", "image/png", "inbox/agents/c1/linux/1/chart.png"),
            "agent:/root/draft.md" to ExternalFileView.Missing("draft.md", "/root/draft.md"),
        )
        val out = replyFiles(listOf(sent), named, views, changed = setOf("app/src/Backup.kt"))
        assertEquals(listOf("chart.png", "Backup.kt", "draft.md", "README.md"), out.map { it.name })
        assertEquals(listOf(ChatFile.Status.READY, ChatFile.Status.READY, ChatFile.Status.MISSING, ChatFile.Status.LOOKING), out.map { it.status })
        assertEquals(listOf(false, true, false, false), out.map { it.changed })
        // Once the turn's changes list its lines, it isn't here too; a document the agent wrote still is.
        val shown = views + ("agent:/workspace/app/README.md" to ExternalFileView.Ready("README.md", 9, "/w/app/README.md", "text/markdown", "app/README.md"))
        val paths = setOf("app/src/Backup.kt", "app/README.md")
        assertEquals(listOf("chart.png", "draft.md", "README.md"), replyFiles(listOf(sent), named, shown, paths, listed = paths).map { it.name })
        // Copy path gives the path as the agent named it; a file Locus saved, its workspace path.
        assertEquals("/workspace/app/src/Backup.kt", out[1].path)
        assertEquals("inbox/agents/c1/chart.png", out[0].path)
    }

    @Test
    fun `a file on the SSH machine is named with its path, not fetched`() {
        val f = chatFileOf("agent:/home/me/app/out.log", "out.log", "/home/me/app/out.log", ExternalFileView.Remote("out.log", "/home/me/app/out.log"))
        assertEquals(ChatFile.Status.REMOTE, f.status)
        assertFalse(f.ready)
        assertEquals("/home/me/app/out.log", f.path)
    }
}
