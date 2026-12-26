package dev.locus.core.designsystem

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontListFontFamily
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [CodeFont] on Android's own font files, which Robolectric carries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CodeFontTest {
    @get:Rule val folder = TemporaryFolder()

    private fun font(name: String): File = folder.newFile(name).apply {
        val bytes = assertNotNull(Typeface::class.java.classLoader!!.getResourceAsStream("fonts/$name"), "Robolectric has no $name").use { it.readBytes() }
        writeBytes(bytes)
    }

    private fun width(typeface: Typeface, text: String) = Paint().apply { this.typeface = typeface; textSize = 100f }.measureText(text)

    @Test
    fun `the phone's own file is used, not whatever monospace means on the phone`() {
        val file = font("DroidSansMono.ttf")
        val typeface = assertNotNull(CodeFont.typefaceOf(file))
        assertEquals(width(typeface, "WWWW"), width(typeface, "ill."))
        // A listed font, which Compose can embolden; a family made of a Typeface it can't.
        assertIs<FontListFontFamily>(CodeFont.familyOf(file))
    }

    @Test
    fun `a letter the font lacks still shows`() {
        val typeface = assertNotNull(CodeFont.typefaceOf(font("DroidSansMono.ttf")))
        val paint = Paint().apply { this.typeface = typeface }
        listOf("\u0639", "\u4E2D").forEach { assertTrue(paint.hasGlyph(it), it) }
    }

    @Test
    fun `a missing, damaged, cut short or proportional file leaves the system's monospace`() {
        val whole = font("DroidSansMono.ttf").readBytes()
        val bad = listOf(
            File(folder.root, "gone.ttf"),
            folder.root,
            folder.newFile("empty.ttf"),
            folder.newFile("text.ttf").apply { writeText("not a font") },
            folder.newFile("short.ttf").apply { writeBytes(whole.copyOf(200)) },
            font("DroidSans.ttf"),
        )
        bad.forEach {
            assertNull(CodeFont.typefaceOf(it), it.name)
            assertEquals<FontFamily>(FontFamily.Monospace, CodeFont.familyOf(it), it.name)
        }
    }

    @Test
    fun `code, captions and figures share it`() =
        listOf(CodeTextStyle, MonoCaption, LocusType.code, LocusType.mono, LocusType.path, LocusType.source, LocusType.heroFigure, InlineCodeChip.style)
            .forEach { assertEquals(CodeFont.family, it.fontFamily) }
}
