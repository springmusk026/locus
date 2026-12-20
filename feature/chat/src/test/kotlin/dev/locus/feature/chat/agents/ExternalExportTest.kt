package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalShortened
import dev.locus.feature.chat.ChatItem
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * What an agent chat's Share and All chats' export put in the file for items shortened for storage (#677,
 * [fullExportItems]): the full text where its file is still there, else the shortened text and a note.
 */
class ExternalExportTest {
    @get:Rule
    val dir = TemporaryFolder()

    private val cut = ExternalShortened.MARKER
    private val shortened = ExternalShortened("x.txt")

    private fun file(name: String, text: String): File = dir.newFile(name).apply { writeText(text) }

    @Test
    fun `a shortened message and reply go whole from their files, and the reply being written still goes`() = runTest {
        val items = listOf(
            ExternalItem.User("u0", "Here is my log:" + cut + "the end", 0, shortened = shortened),
            ExternalItem.Agent("a1", "Long" + cut + "answer", shortened = shortened),
            ExternalItem.User("u2", "Thanks", 3),
            ExternalItem.Agent("a3", ""),
        )
        val files = mapOf("u0" to file("u0.txt", "Here is my log: every line of it, the end"), "a1" to file("a1.txt", "Long and complete answer"))

        val out = fullExportItems(items, "NOTE", streaming = "Writing…") { files[it.key] }

        assertEquals(
            listOf("Here is my log: every line of it, the end", "Long and complete answer", "Thanks", "Writing…"),
            out.map { (it as? ChatItem.User)?.text ?: (it as ChatItem.Assistant).text },
        )
    }

    @Test
    fun `a tool call's cut title is found in its file, and one whose file is gone says so`() = runTest {
        val title = "Run `" + "x".repeat(30) + " && echo done`"
        val short = title.take(10) + cut + title.takeLast(10)
        fun call(key: String) = ExternalItem.Tool(
            key, AcpToolCall("id-$key", short, AcpToolKind.EXECUTE, AcpToolStatus.COMPLETED, content = listOf(AcpToolContent.Text("out"))), shortened = shortened,
        )
        // Only its output was shortened: the title exported is already whole.
        val outputOnly = ExternalItem.Tool("t2", AcpToolCall("id-t2", "Read notes.md", AcpToolKind.READ, AcpToolStatus.COMPLETED), shortened = shortened)
        val kept = file("t0.txt", title + "\n\n" + "the whole output")

        val out = fullExportItems(listOf(call("t0"), call("t1"), outputOnly), "NOTE") { if (it.key == "t0") kept else null }

        assertEquals(listOf(title, short + "\n\nNOTE", "Read notes.md"), out.map { (it as ChatItem.Note).text })
    }

    @Test
    fun `a title whose end also appears in the part that was cut out is exported whole (#701)`() = runTest {
        val title = "Run head-tail-the middle-tail"
        val short = "Run head-" + cut + "tail"
        val call = ExternalItem.Tool(
            "t0", AcpToolCall("id-t0", short, AcpToolKind.EXECUTE, AcpToolStatus.COMPLETED, content = listOf(AcpToolContent.Text("out"))), shortened = shortened,
        )
        val kept = file("t0.txt", title + "\n\n" + "the whole output")

        val out = fullExportItems(listOf(call), "NOTE") { kept }

        assertEquals(listOf(title), out.map { (it as ChatItem.Note).text })
    }

    @Test
    fun `nothing shortened is exported as it is`() = runTest {
        val items = listOf(ExternalItem.User("u0", "Fix it", 0), ExternalItem.Agent("a1", "Done."))
        var asked = false

        val out = fullExportItems(items, "NOTE") { asked = true; null }

        assertEquals(exportItems(items), out)
        assertFalse(asked, "no file is looked for")
    }
}
