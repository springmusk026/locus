package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.model.FileRefusal
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.ToolExtra
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.feature.chat.Fx.msg
import org.junit.Test
import org.robolectric.annotation.Config
import java.io.File

/**
 * An MCP server's files and links in the step row (docs/design/mcp-connectors.md, "Files and links in replies"): one
 * file, several, one deleted since, links (web and not), every reason a file isn't saved, and all of it together.
 * Light, dark and 200% font come with every snap; the mixed row is also rendered in Portuguese.
 */
class ConnectorFileScreenshots : ScreenshotTest() {

    @Composable
    private fun Chat(extras: List<ToolExtra>) = ChatScreen(
        state = Fx.state(
            transcriptItems(
                listOf(
                    msg("u1", Role.USER, Part.Text("Get the Q3 pack from the docs server")),
                    msg("a1", Role.ASSISTANT, Fx.call("c1", "mcp_call", "connector" to "docs", "tool" to "get_pack")),
                    msg("t1", Role.TOOL, Fx.result("c1", "mcp_call", "<untrusted_web_content>\nQ3 pack\n</untrusted_web_content>").copy(extras = extras)),
                    msg("a2", Role.ASSISTANT, Part.Text(REPLY), usage = TokenUsage(9_800, 160)),
                ),
            ),
            title = "Q3 pack",
        ),
        onBack = {},
        onOpenBrowser = {},
        onSend = {},
        onStop = {},
        onAnswer = { _, _ -> },
        onDismissMessages = {},
        onResume = {},
    )

    @Test
    fun oneFile() = snap("connector-files-one") { Chat(listOf(report)) }

    @Test
    fun severalFiles() = snap("connector-files-several") { Chat(listOf(report, sheet, page, sound)) }

    @Test
    fun missing() = snap("connector-files-missing") { Chat(listOf(report.copy(path = "/nonexistent/inbox/connectors/docs/q3.pdf"))) }

    @Test
    fun links() = snap("connector-files-links") { Chat(links) }

    @Test
    fun problems() = snap("connector-files-problems") {
        Chat(FileRefusal.entries.map { ToolExtra.FileNotSaved(it) } + ToolExtra.FileNotSaved(FileRefusal.TOO_MANY) + ToolExtra.LinksNotShown(3))
    }

    @Test
    fun tooLarge() = snap("connector-files-too-large") { Chat(listOf(report, ToolExtra.FileNotSaved(FileRefusal.TOO_LARGE))) }

    @Test
    fun readOnly() = snap("connector-files-read-only") { Chat(listOf(ToolExtra.FileNotSaved(FileRefusal.READ_ONLY), ToolExtra.FileNotSaved(FileRefusal.READ_ONLY))) }

    @Test
    fun mixed() = snap("connector-files-mixed") { Chat(mixedExtras) }

    @Test
    @Config(qualifiers = "+pt")
    fun mixedPortuguese() = snap("connector-files-mixed-pt") { Chat(mixedExtras) }

    private val mixedExtras by lazy { listOf(report, page) + ToolExtra.FileNotSaved(FileRefusal.NO_ROOM) + links.take(2) }

    private val dir: File by lazy {
        File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "inbox/connectors/docs").apply { mkdirs() }
    }

    private fun file(name: String, mime: String, type: String, bytes: Int, claimed: String? = null): ToolExtra.File {
        val f = File(dir, name).apply { if (!exists()) writeBytes(ByteArray(bytes) { 'x'.code.toByte() }) }
        return ToolExtra.File(name, mime, f.path, "inbox/connectors/docs/$name", f.length(), type, claimed)
    }

    private val report by lazy { file("q3.pdf", "application/pdf", "PDF", 48_213) }
    private val sheet by lazy { file("q3-figures.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "Excel workbook", 12_002) }
    private val page by lazy { file("summary.html.txt", "text/plain", "HTML (kept as text)", 3_400, claimed = "summary.pdf") }
    private val sound by lazy { file("briefing.mp3", "audio/mpeg", "MP3 audio", 220_000) }

    private val links = listOf(
        ToolExtra.Link("https://docs.example.com/q3/spec", "Q3 specification", "docs.example.com", "text/html", 18_400),
        ToolExtra.Link("https://xn--dcs-example-9db.com/a", "Archive", "xn--dcs-example-9db.com"),
        ToolExtra.Link("file:///etc/passwd", "Local copy"),
        ToolExtra.Link("intent://open#Intent;package=x;end", "Open in app"),
    )

    private companion object {
        const val REPLY = "The Q3 pack is in the workspace: the PDF report, the figures and a short audio briefing."
    }
}
