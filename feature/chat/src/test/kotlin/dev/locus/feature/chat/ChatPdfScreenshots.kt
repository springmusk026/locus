package dev.locus.feature.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import dev.locus.core.model.ProposedPlan
import dev.locus.core.screenshot.ScreenshotTest
import org.junit.Test
import java.time.ZoneOffset

/** A chat's PDF as its first page is drawn: the title, the date, the line on what an AI wrote, and the turns. */
class ChatPdfScreenshots : ScreenshotTest() {
    private val items = listOf(
        ChatItem.User("u1", "Why does the build take four minutes?"),
        ChatItem.Note("n1", "Let me look at the build scan first."),
        ChatItem.ToolCall("t1", "run_command", """{"command":"./gradlew help --scan"}""", null),
        ChatItem.Assistant("a1", "Most of it is one task.\n\n- `lint` runs on every module\n- the cache is off\n\n```properties\norg.gradle.caching=true\n```"),
        ChatItem.User("u2", "Fix it."),
        ChatItem.Plan("p1", ProposedPlan("Faster builds", listOf("Turn the build cache on", "Run lint on changed modules")), PlanStatus.Waiting),
    )

    @Test
    fun page() = snap("chat-export-pdf", heightDp = 600) {
        val markdown = ChatExport.markdown("Slow builds", 1_793_448_000_000, items, ZoneOffset.UTC, exportWords(LocalContext.current))
        // The page is always black on white paper, whatever the theme.
        Canvas(Modifier.fillMaxWidth().aspectRatio(ChatPdf.PAGE_WIDTH / ChatPdf.PAGE_HEIGHT.toFloat()).background(Color.White)) {
            drawIntoCanvas {
                it.nativeCanvas.scale(size.width / ChatPdf.PAGE_WIDTH, size.width / ChatPdf.PAGE_WIDTH)
                ChatPdf.draw(it.nativeCanvas, ChatPdf.pages(markdown).first(), "1 / 1")
            }
        }
    }
}
