package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.LayoutDirection
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Messages in Arabic and English, in both an English and an Arabic app: each block reads by its own text (#974). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h1400dp-mdpi")
class ArabicTextTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val host = A11yHost(compose)

    @Before fun setUp() = host.register()

    @After fun tearDown() = host.close()

    private class Shown(val text: String, val layout: TextLayoutResult, val at: Rect) {
        val rtl get() = layout.getParagraphDirection(0) == ResolvedTextDirection.Rtl

        /** Where the first line's ink starts and ends on the screen. */
        val left get() = at.left + layout.getLineLeft(0)
        val right get() = at.left + layout.getLineRight(0)
    }

    private fun show(direction: LayoutDirection, content: @Composable () -> Unit): List<Shown> {
        host.show { CompositionLocalProvider(LocalLayoutDirection provides direction) { content() } }
        compose.waitForIdle()
        return compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes().flatMap(::texts)
    }

    private fun texts(node: SemanticsNode): List<Shown> {
        val out = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(out)
        return out.map { Shown(it.layoutInput.text.text, it, node.boundsInRoot) }
    }

    private fun List<Shown>.of(part: String) = first { part in it.text }

    private val both = LayoutDirection.entries

    @Test
    fun `each paragraph reads by its own text, whatever the app's language`() = both.forEach { app ->
        val shown = show(app) { AssistantMarkdown("مرحبا، هذا Locus.\n\nHello from Locus.\n\n## عنوان") }
        assertEquals(listOf(true, false, true), listOf("مرحبا", "Hello", "عنوان").map { shown.of(it).rtl }, "$app")
        assertTrue(shown.of("مرحبا").left > shown.of("Hello").left, "Arabic is at the right: $app")
        host.close()
    }

    /** Short ones too: a heading or a quote as wide as its words would stay on the app's side. */
    @Test
    fun `short headings and quotes start at the page's edge on their own side`() = both.forEach { app ->
        val shown = show(app) { AssistantMarkdown("## عنوان\n\n## Title\n\n> اقتباس\n\n> Quoted\n\nنص\n\nText") }
        for (arabic in listOf("عنوان", "اقتباس", "نص")) assertTrue(shown.of(arabic).right > 330f, "$arabic at ${shown.of(arabic).right}: $app")
        for (english in listOf("Title", "Quoted", "Text")) assertTrue(shown.of(english).left < 30f, "$english at ${shown.of(english).left}: $app")
        host.close()
    }

    @Test
    fun `a list's markers are on the side its text starts, and one English item stays in line`() = both.forEach { app ->
        val shown = show(app) { AssistantMarkdown("1. افتح الإعدادات\n2. Restart the phone\n3. جرّب مرة أخرى\n") }
        val arabic = shown.of("افتح")
        val english = shown.of("Restart")
        assertTrue(shown.first { it.text.trim().startsWith("1") }.left >= arabic.right - 1f, "the marker is right of the text: $app")
        assertTrue(!english.rtl)
        assertEquals(arabic.right, english.right, 2f, "$app")
        host.close()
    }

    @Test
    fun `an English list in an Arabic app keeps its markers at the left`() {
        val shown = show(LayoutDirection.Rtl) { AssistantMarkdown("- First thing\n- Second thing\n") }
        val item = shown.of("First")
        assertTrue(shown.first { it.text.trim() in setOf("•", "◦", "▪") }.right <= item.left + 1f)
    }

    @Test
    fun `an Arabic table starts at the right, an English one at the left`() = both.forEach { app ->
        val arabic = show(app) { AssistantMarkdown("| الاسم | الحجم |\n|---|---|\n| ملف | 12 |") }
        assertTrue(arabic.of("الاسم").left > arabic.of("الحجم").right, "$app")
        host.close()
        val english = show(app) { AssistantMarkdown("| Name | Size |\n|---|---|\n| File | 12 |") }
        assertTrue(english.of("Name").right < english.of("Size").left, "$app")
        host.close()
    }

    @Test
    fun `a code block under Arabic text starts at the left`() {
        val shown = show(LayoutDirection.Rtl) { AssistantMarkdown("شغّل هذا:\n\n```sh\n./gradlew test # تشغيل\n```\n") }
        val code = shown.of("./gradlew")
        assertTrue(!code.rtl)
        assertTrue(code.left < 60f, "${code.left}")
    }

    @Test
    fun `a message the user wrote reads by its own words`() = both.forEach { app ->
        val shown = show(app) { UserBubble("شغّل npm test من فضلك.", emptyList(), onEdit = {}) }
        assertTrue(shown.of("شغّل").rtl, "$app")
        host.close()
        assertTrue(!show(app) { UserBubble("Run the tests.", emptyList(), onEdit = {}) }.of("Run").rtl, "$app")
        host.close()
    }

    @Test
    fun `a quote leaves the marks around code behind`() {
        assertEquals("شغّل ls الآن", QuoteText.tidy("شغّل \u2066ls\u2069 الآن"))
    }

    @Test
    fun `an exported paragraph in Arabic starts at the right, code never does`() {
        val blocks = listOf(PdfBlock("مرحبا يا Locus كيف الحال", PdfStyle.Body), PdfBlock("Hello مرحبا", PdfStyle.Body), PdfBlock("مرحبا = 1", PdfStyle.Code))
        val lines = PdfLayout.paginate(blocks, width = 50f, height = 900f) { t, _ -> t.length * 5f }.single()
        val arabic = lines.takeWhile { "Hello" !in it.text }
        assertTrue(arabic.size > 1 && arabic.any { it.text.startsWith("Locus") }, "a line starting with a Latin word: ${arabic.map { it.text }}")
        assertTrue(arabic.all { it.rtl })
        assertTrue(lines.drop(arabic.size).none { it.rtl })
    }
}
