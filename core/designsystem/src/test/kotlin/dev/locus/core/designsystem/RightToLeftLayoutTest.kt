package dev.locus.core.designsystem

import android.content.pm.ApplicationInfo
import androidx.compose.ui.text.AnnotatedString
import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Shared components in a right-to-left layout, with text of both directions (docs/design/localization.md, "Right to left and digits"). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class RightToLeftLayoutTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(direction: LayoutDirection = LayoutDirection.Rtl, content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            // As the app's manifest says (supportsRtl): without it a sheet's own window never turns around.
            it.applicationInfo.flags = it.applicationInfo.flags or ApplicationInfo.FLAG_SUPPORTS_RTL
            it.setContent { LocusTheme { CompositionLocalProvider(LocalLayoutDirection provides direction) { Column { content() } } } }
        }
        compose.waitForIdle()
    }

    /** How [text]'s node was laid out. */
    private fun laidOut(text: String): TextLayoutResult {
        val out = mutableListOf<TextLayoutResult>()
        val node = compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
        node.config[SemanticsActions.GetTextLayoutResult].action!!(out)
        return out.single()
    }

    /** Whether the first line of [text] ends at the right edge of its room (or starts at the left one). */
    private fun atRight(text: String) = laidOut(text).let { it.getLineRight(0) >= it.size.width - 2f }

    @Test
    fun `an English title in an Arabic list reads left to right and stays at the right, above an Arabic subtitle`() {
        show { ListRow("Fix the build (v2).", subtitle = "منذ ٣ دقائق", trailing = { Text("x") }) }
        assertEquals(ResolvedTextDirection.Ltr, laidOut("Fix the build (v2).").getParagraphDirection(0))
        assertTrue(atRight("Fix the build (v2)."))
        assertEquals(ResolvedTextDirection.Rtl, laidOut("منذ ٣ دقائق").getParagraphDirection(0))
        assertTrue(atRight("منذ ٣ دقائق"))
    }

    @Test
    fun `an Arabic title in an English list reads right to left and stays at the left`() {
        show(LayoutDirection.Ltr) { ListRow("إصلاح البناء (الثاني).", subtitle = "3 minutes ago") }
        assertEquals(ResolvedTextDirection.Rtl, laidOut("إصلاح البناء (الثاني).").getParagraphDirection(0))
        assertEquals(0f, laidOut("إصلاح البناء (الثاني).").getLineLeft(0), 2f)
    }

    @Test
    fun `an Arabic sentence that starts with Locus follows the app, not its first word`() {
        val text = "Locus يعمل على هاتفك"
        // An AnnotatedString, since a plain String's layout result is rebuilt without the layout's direction.
        show { SupportingText(AnnotatedString(text), Modifier.fillMaxWidth()) }
        assertEquals(ResolvedTextDirection.Rtl, laidOut(text).getParagraphDirection(0))
    }

    @Test
    fun `a sheet turns around with the screen under it`() {
        show { ConfirmSheet("حذف المحادثة؟", confirmLabel = "حذف", onConfirm = {}, onDismiss = {}) }
        val title = compose.onNodeWithText("حذف المحادثة؟", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(title.right.value > 300f, "$title")
    }

    @Test
    fun `a destination's arrow points the way its words read, and TalkBack leaves it out`() {
        assertEquals("الإعدادات ← النماذج", destinationPath("الإعدادات", "النماذج"))
        assertEquals("الإعدادات, النماذج", destinationSpeech("الإعدادات ← النماذج"))
        assertEquals("Settings → Models and network", destinationPath("Settings", "Models and network"))
    }

    @Test
    fun `a path reads left to right, also when a folder is named in Arabic`() {
        val path = "مشروع/src/main.kt"
        show { SupportingText(path, Modifier.fillMaxWidth(), style = LocusType.path) }
        assertEquals(ResolvedTextDirection.Ltr, laidOut(path).getParagraphDirection(0))
        assertTrue(atRight(path))
    }

    @Test
    fun `a value is at its row's end whatever language it is in`() {
        show {
            KeyValueRow("الإصدار", "claude-haiku-4-5")
            KeyValueRow("الحالة", "متصل")
        }
        assertEquals(0f, laidOut("claude-haiku-4-5").getLineLeft(0), 2f)
        assertEquals(0f, laidOut("متصل").getLineLeft(0), 2f)
    }

    @Test
    fun `a diff keeps its sign at the left of its code`() {
        show { DiffLine("+val x = 1", kind = DiffLineKind.Added) }
        val sign = compose.onNodeWithText("+", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val code = compose.onNodeWithText("val x = 1", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(sign.right <= code.left, "$sign $code")
        assertEquals(ResolvedTextDirection.Ltr, laidOut("val x = 1").getParagraphDirection(0))
    }

    @Test
    fun `the first bar of a chart is at the right, and a tap there picks it`() {
        val picked = mutableListOf<Int?>()
        show { BarChart(List(4) { listOf(1f) }, listOf(Color.Red), selected = null, onSelect = { picked += it }, description = "chart") }
        compose.onNodeWithContentDescription("chart").performTouchInput { click(Offset(width - 5f, 20f)) }
        compose.waitForIdle()
        assertEquals(listOf<Int?>(0), picked)
    }

    @Test
    fun `an address and a password read left to right`() {
        show {
            PasswordField("sk-abc.", {}, "المفتاح")
        }
        // Masked, but laid out as it will be shown.
        assertEquals(ResolvedTextDirection.Ltr, laidOut("•".repeat(7)).getParagraphDirection(0))
    }

    @Test
    fun `a style with a direction of its own keeps it, one without gets the text's`() {
        val style = TextStyle()
        assertEquals(style, style.directedBy("مرحبا", LayoutDirection.Rtl))
        assertEquals(style, style.directedBy("Hello", LayoutDirection.Ltr))
        assertEquals(TextDirection.Ltr, style.directedBy("12.5k", LayoutDirection.Rtl).textDirection)
        assertEquals(TextAlign.Right, style.directedBy("Hello", LayoutDirection.Rtl).textAlign)
        assertEquals(TextDirection.Content, style.directedBy("مرحبا", LayoutDirection.Ltr).textDirection)
        assertEquals(TextAlign.Left, style.directedBy("مرحبا", LayoutDirection.Ltr).textAlign)
        val centred = TextStyle(textAlign = TextAlign.Center, textDirection = TextDirection.Ltr)
        assertEquals(centred, centred.directedBy("مرحبا", LayoutDirection.Rtl))
    }

    @Test
    fun `a page opens from the reading direction's end`() {
        assertEquals(-PageMotion.travel(1000, LayoutDirection.Ltr), PageMotion.travel(1000, LayoutDirection.Rtl))
        assertTrue(PageMotion.travel(1000, LayoutDirection.Ltr) > 0)
    }

    @Test
    fun `a count and its unit use one kind of digit`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("ar-EG")) }
        val arabic = context.createConfigurationContext(config).resources
        for (n in listOf(942L, 12_000L, 12_400L, 250_000L, 1_000_000L, 250_000_000L, 1_087_500_000L)) {
            val text = compactCount(arabic, n)
            assertTrue(text.none { it in '0'..'9' } && text.any(Char::isDigit), text)
        }
        assertEquals("١٢", compactCount(arabic, 12_000).filter(Char::isDigit))
        assertEquals("12.4k", compactCountEnglish(12_400))
        assertEquals("1M", compactCount(context.resources, 1_000_000))
    }
}
