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

/** Pictures in a model's own reply (docs/design/reply-pictures.md): with text, alone, several, and each that isn't shown. */
class ReplyPictureScreenshots : ScreenshotTest() {

    @Composable
    private fun Chat(text: String?, pictures: List<ToolExtra>) = ChatScreen(
        state = Fx.state(
            transcriptItems(
                listOf(
                    msg("u1", Role.USER, Part.Text("Draw a small house at dusk")),
                    msg("a1", Role.ASSISTANT, *listOfNotNull(text?.let { Part.Text(it) }, Part.ReplyPictures(pictures)).toTypedArray(), usage = TokenUsage(1_200, 1_290)),
                ),
            ),
            title = "A small house",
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
    fun withText() = snap("reply-pictures-text") { Chat("Here is a small house at dusk, with one lit window.", houses.take(1)) }

    @Test
    fun alone() = snap("reply-pictures-alone") { Chat(null, houses.take(1)) }

    @Test
    fun several() = snap("reply-pictures-several") { Chat("Three versions:", houses) }

    @Test
    fun refused() = snap("reply-pictures-refused") { Chat(null, NotShownReason.entries.map { ToolExtra.PictureNotShown(it) }) }

    @Test
    @Config(qualifiers = "+ar-ldrtl")
    fun arabic() = snap("reply-pictures-ar") { Chat(null, houses + ToolExtra.PictureNotShown(NotShownReason.ADDRESS_ONLY)) }

    private val dir: File by lazy {
        File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "reply-picture-shots").apply { mkdirs() }
    }

    private val houses: List<ToolExtra> by lazy {
        listOf(0xFF3A4A7A.toInt(), 0xFF7A4A5E.toInt(), 0xFF2E5A5A.toInt()).mapIndexed { i, sky ->
            val file = File(dir, "image-${i + 1}.png")
            file.outputStream().use { house(sky).compress(Bitmap.CompressFormat.PNG, 100, it) }
            ToolExtra.Picture(Part.Attachment(file.name, "image/png", file.path, file.name, file.length(), SIZE, SIZE))
        }
    }

    private fun house(sky: Int): Bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888).also { bitmap ->
        val canvas = Canvas(bitmap)
        fun box(l: Float, t: Float, r: Float, b: Float, colour: Int) = canvas.drawRect(l * SIZE, t * SIZE, r * SIZE, b * SIZE, Paint().apply { color = colour })
        canvas.drawColor(sky)
        box(0f, 0.75f, 1f, 1f, 0xFF23302A.toInt())
        box(0.3f, 0.45f, 0.7f, 0.8f, 0xFFB08A6A.toInt())
        box(0.25f, 0.38f, 0.75f, 0.46f, 0xFF5A3A2E.toInt())
        box(0.38f, 0.54f, 0.48f, 0.64f, 0xFFFFD98A.toInt())
        box(0.55f, 0.6f, 0.63f, 0.8f, 0xFF4A3226.toInt())
    }

    private companion object {
        const val SIZE = 800
    }
}
