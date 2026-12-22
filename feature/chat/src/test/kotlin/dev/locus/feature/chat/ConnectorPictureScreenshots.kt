package dev.locus.feature.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.runtime.Composable
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.model.NotShownReason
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
 * An MCP server's pictures in the step row (docs/design/mcp-connectors.md, "Pictures in replies"): the ones the model
 * saw, the ones only the user sees, and each reason a picture isn't shown. Light, dark and 200% font come with every
 * snap; the mixed row is also rendered in Spanish.
 */
class ConnectorPictureScreenshots : ScreenshotTest() {

    @Composable
    private fun Chat(result: Part.ToolResult) = ChatScreen(
        state = Fx.state(
            transcriptItems(
                listOf(
                    msg("u1", Role.USER, Part.Text("Chart this quarter's sales from the dashboard")),
                    msg("a1", Role.ASSISTANT, Fx.call("c1", "mcp_call", "connector" to "dashboard", "tool" to "sales_chart")),
                    msg("t1", Role.TOOL, result),
                    msg("a2", Role.ASSISTANT, Part.Text(REPLY), usage = TokenUsage(9_800, 160)),
                ),
            ),
            title = "Quarterly sales",
        ),
        onBack = {},
        onOpenBrowser = {},
        onSend = {},
        onStop = {},
        onAnswer = { _, _ -> },
        onDismissMessages = {},
        onResume = {},
    )

    private fun result(images: List<Part.Attachment> = emptyList(), extras: List<ToolExtra> = emptyList()) =
        Fx.result("c1", "mcp_call", "<untrusted_web_content>\nSales by month\n</untrusted_web_content>").copy(images = images, extras = extras)

    private fun notShown(vararg reasons: NotShownReason) = reasons.map { ToolExtra.PictureNotShown(it) }

    @Test
    fun sent() = snap("connector-pictures-sent") { Chat(result(images = charts.take(1))) }

    @Test
    fun onlyYouOne() = snap("connector-pictures-only-you-1") { Chat(result(extras = charts.take(1).map { ToolExtra.Picture(it) })) }

    @Test
    fun onlyYouTwo() = snap("connector-pictures-only-you-2") { Chat(result(extras = charts.map { ToolExtra.Picture(it) })) }

    @Test
    fun tooLarge() = snap("connector-pictures-too-large") { Chat(result(extras = notShown(NotShownReason.TOO_LARGE))) }

    @Test
    fun broken() = snap("connector-pictures-broken") { Chat(result(extras = notShown(NotShownReason.BROKEN, NotShownReason.BROKEN))) }

    @Test
    fun unsupported() = snap("connector-pictures-unsupported") { Chat(result(extras = notShown(NotShownReason.UNSUPPORTED))) }

    @Test
    fun tooMany() = snap("connector-pictures-too-many") { Chat(result(images = charts, extras = notShown(NotShownReason.TOO_MANY, NotShownReason.TOO_MANY))) }

    @Test
    fun storageFull() = snap("connector-pictures-storage-full") { Chat(result(extras = notShown(NotShownReason.STORAGE_FULL))) }

    @Test
    fun copyGone() = snap("connector-pictures-missing") {
        Chat(result(extras = listOf(ToolExtra.Picture(charts[0].copy(path = "/nonexistent/connector-images/c/gone.png")))))
    }

    @Test
    fun mixed() = snap("connector-pictures-mixed") { Chat(mixedResult) }

    @Test
    @Config(qualifiers = "+es")
    fun mixedSpanish() = snap("connector-pictures-mixed-es") { Chat(mixedResult) }

    private val mixedResult by lazy {
        result(extras = charts.map { ToolExtra.Picture(it) } + notShown(NotShownReason.UNSUPPORTED, NotShownReason.TOO_LARGE, NotShownReason.TOO_LARGE))
    }

    private val dir: File by lazy {
        File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "connector-picture-shots").apply { mkdirs() }
    }

    /** Two bar charts, as a dashboard's server might draw them. */
    private val charts: List<Part.Attachment> by lazy {
        listOf("image-1" to 0xFF2E7A5A.toInt(), "image-2" to 0xFF7A4A2E.toInt()).map { (name, colour) ->
            val file = File(dir, "$name.png")
            if (!file.exists()) file.outputStream().use { chart(800, 600, colour).compress(Bitmap.CompressFormat.PNG, 100, it) }
            Part.Attachment("$name.png", "image/png", file.path, "$name.png", file.length(), 800, 600)
        }
    }

    private fun chart(w: Int, h: Int, colour: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xFFFAFAF7.toInt())
        val bar = Paint().apply { color = colour }
        val heights = listOf(0.35f, 0.55f, 0.45f, 0.7f, 0.6f, 0.85f)
        heights.forEachIndexed { i, f ->
            val left = w * (0.08f + i * 0.145f)
            canvas.drawRect(left, h * (0.92f - f), left + w * 0.1f, h * 0.92f, bar)
        }
        canvas.drawRect(w * 0.05f, h * 0.92f, w * 0.95f, h * 0.925f, Paint().apply { color = 0xFF555555.toInt() })
        return bitmap
    }

    private companion object {
        const val REPLY = "Sales rose in five of six months; June was the best month, about 2.4 times January."
    }
}
