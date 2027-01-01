package dev.locus.feature.chat

import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withAnnotation
import com.mikepenz.markdown.m3.Markdown
import dev.locus.core.designsystem.LocusFeedback
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Tone
import dev.locus.core.markdown.rememberMathText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** A long press shows the platform's magnifier, which has no surface to close under Robolectric: none is drawn here. */
@Suppress("UnusedParameter") // The platform's signatures.
@Implements(android.widget.Magnifier::class)
class NoMagnifier {
    @Implementation fun show(sourceCenterX: Float, sourceCenterY: Float) = Unit

    @Implementation fun show(sourceCenterX: Float, sourceCenterY: Float, magnifierCenterX: Float, magnifierCenterY: Float) = Unit

    @Implementation fun update() = Unit

    @Implementation fun dismiss() = Unit
}

/** Quote in a reply's selection toolbar, Quote reply in its menu and for TalkBack, and how a selection reads (docs/design/quote-reply.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi", shadows = [NoMagnifier::class])
class QuoteUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val host = A11yHost(compose)

    @Before fun setUp() = host.register()

    @After fun tearDown() = host.close()

    private val said = mutableListOf<String>()
    private val noFeedback = object : LocusFeedback {
        override fun show(message: String, tone: Tone, action: String?, onAction: (() -> Unit)?, onDismiss: (() -> Unit)?) {
            said += message
        }
    }

    /** The toolbar as Android would show it, recording what the selection offers. */
    private class Toolbar : TextContextMenuProvider {
        var data: TextContextMenuDataProvider? = null
        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
            data = dataProvider
            awaitCancellation()
        }
    }

    @Test
    fun `the selection toolbar offers Quote, which passes the selected text on and clears the selection`() {
        val toolbar = Toolbar()
        val quoted = mutableListOf<String>()
        val state = SelectionState()
        host.show {
            CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides toolbar) {
                QuotableSelection(onQuote = { quoted += it }, state = state) { Text("Paragraph about caching", style = LocusType.body) }
            }
        }
        compose.onNodeWithText("Paragraph about caching").performTouchInput { longClick() }
        // It comes up in a coroutine of the selection's own, not always by the first idle.
        compose.waitUntil(TOOLBAR_MS) { toolbar.data != null }
        val items = assertNotNull(toolbar.data, "the toolbar didn't show").data().components.filterIsInstance<TextContextMenuItem>()
        val quote = items.single { it.label == "Quote" }
        var closed = false
        compose.runOnUiThread { quote.onClick(object : TextContextMenuSession { override fun close() { closed = true } }) }
        compose.waitForIdle()
        assertEquals(1, quoted.size)
        assertTrue(quoted.single().isNotBlank() && quoted.single() in "Paragraph about caching", quoted.single())
        assertTrue(closed)
        assertTrue(state.selectedTexts.isEmpty())
    }

    @Test
    fun `without a quoting screen a reply's selection has no Quote`() {
        val toolbar = Toolbar()
        host.show {
            CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides toolbar) {
                AssistantMarkdown("Plain words to select", quotable = true)
            }
        }
        compose.onNode(hasText("Plain words to select", substring = true)).performTouchInput { longClick() }
        // It comes up in a coroutine of the selection's own, not always by the first idle.
        compose.waitUntil(TOOLBAR_MS) { toolbar.data != null }
        val labels = assertNotNull(toolbar.data, "the toolbar didn't show").data().components.filterIsInstance<TextContextMenuItem>().map { it.label }
        assertTrue("Quote" !in labels, labels.toString())
    }

    @Test
    fun `TalkBack offers Quote reply right after Copy, and it quotes the whole reply`() {
        val whole = mutableListOf<String>()
        host.show {
            val handler = QuoteHandler(QuoteActions(addWhole = { whole += it; QuoteAdd.ADDED }), noFeedback, LocalResources.current)
            CompositionLocalProvider(LocalQuoteHandler provides handler) { AssistantText("An **answer** with `code`.") }
        }
        val labels = host.labels()
        assertEquals("Quote reply", labels[1], labels.toString())
        host.invoke("Quote reply")
        assertEquals(listOf("An **answer** with `code`."), whole)
    }

    @Test
    fun `no Quote reply where nothing can be quoted`() {
        host.show { AssistantText("An answer.") }
        assertTrue("Quote reply" !in host.labels())
    }

    @Test
    fun `at the limit, or shortened, the chat says so`() {
        val resources = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().resources
        val full = QuoteHandler(QuoteActions(add = { QuoteAdd.FULL }), noFeedback, resources)
        val long = QuoteHandler(QuoteActions(add = { QuoteAdd.SHORTENED }), noFeedback, resources)
        full.quote("x")
        long.quote("y")
        assertEquals(0, full.added)
        assertEquals(1, long.added)
        assertEquals(listOf("A message can quote up to 10 passages.", "Long passage: only its start and end were quoted."), said)
    }

    @Test
    fun `a reply's selection reads as its blocks, list items, table rows, code and maths`() {
        val state = SelectionState()
        val markdown = "Intro paragraph.\n\n- one\n- two\n\n| Name | Size |\n|---|---|\n| cache | 4 MB |\n\n```\n  indented\ncode\n```\n\nThe area is \$x^2\$ here."
        host.show {
            QuotableSelection(onQuote = {}, state = state) {
                val math = rememberMathText(markdown, LocusType.body, MaterialTheme.colorScheme.onBackground)
                Markdown(rememberSavedMarkdown(math.markdown), components = SavedChatComponents, annotator = math.annotator, inlineContent = math.inlineContent)
            }
        }
        compose.runOnUiThread { state.selectAll() }
        compose.waitForIdle()
        val quote = QuoteText.of(state.selectedTexts)
        val lines = quote.lines()
        assertEquals("Intro paragraph.", lines.first(), quote)
        assertTrue(lines.any { it.endsWith(" one") && it.length <= " one".length + 3 }, quote)
        assertTrue("Name | Size" in lines, quote)
        assertTrue("cache | 4 MB" in lines, quote)
        assertTrue("  indented" in lines && "code" in lines, quote)
        assertTrue(lines.any { "x^2" in it && it.startsWith("The area is") }, quote)
        assertTrue("\uFFFD" !in quote && "\n\n\n" !in quote, quote)
    }

    @Test
    fun `blocks join by their tags`() {
        fun cell(row: Int, col: Int, text: String) = buildAnnotatedString { withAnnotation(QuoteText.CELL, "$row,$col") { append(text) } }
        val code = buildAnnotatedString { withAnnotation(QuoteText.CODE, "") { append("  if (x) {\n    y()\n  }\n") } }
        val texts = listOf(
            AnnotatedString("  Heading  "), AnnotatedString("1."), AnnotatedString("first item"), AnnotatedString("•"), AnnotatedString("bullet"),
            cell(0, 0, "A"), cell(0, 1, "B"), cell(1, 0, "1"), cell(1, 1, "2"),
            code, AnnotatedString("after\u200B\n\n\n\nthe gap\uFFFD"), AnnotatedString(" "),
        )
        assertEquals("Heading\n1. first item\n• bullet\nA | B\n1 | 2\n  if (x) {\n    y()\n  }\nafter\n\nthe gap", QuoteText.of(texts))
        assertEquals("  only code", QuoteText.of(listOf(buildAnnotatedString { withAnnotation(QuoteText.CODE, "") { append("\n  only code\n") } })))
    }

    private companion object {
        const val TOOLBAR_MS = 5_000L
    }

    @Test
    fun `Read from here reads from the selected paragraph, past code and a table`() {
        val toolbar = Toolbar()
        val asked = mutableListOf<ReadFrom>()
        val markdown = "# Title\n\nFirst **one**. More.\n\n```\ncode\n```\n\n| A | B |\n|---|---|\n| c | d |\n\n- an item\n- Deploying\n\nLast."
        host.show {
            CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides toolbar) { AssistantText(markdown, onReadFrom = { asked += it }) }
        }
        compose.onNodeWithText("Deploying").performTouchInput { longClick() }
        compose.waitUntil(TOOLBAR_MS) { toolbar.data != null }
        val items = assertNotNull(toolbar.data).data().components.filterIsInstance<TextContextMenuItem>()
        assertTrue(items.none { it.label == "Quote" })
        compose.runOnUiThread { items.single { it.label == "Read from here" }.onClick(object : TextContextMenuSession { override fun close() = Unit }) }
        compose.waitForIdle()
        val spoken = { text: String -> SpokenText.of(SpeechText.prepare(text), "a secret") }
        val text = spoken(markdown)
        assertEquals("Deploying. Last.", text.pieces(asked.single().sentence(text, spoken), 100, joined = true).joinToString(" ") { it.text })
    }

    @Test
    fun `a selection in code alone has no place to read from`() {
        val code = buildAnnotatedString { withAnnotation(QuoteText.CODE, "") { append("val x = 1") } }
        assertEquals(null, ReadFrom.of("```\nval x = 1\n```", listOf(code)))
    }
}
