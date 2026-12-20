package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.WebSource
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The Sources row under a reply (docs/design/web-sources.md): what it lists, folding, TalkBack, and the link check on a tap. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class SourcesRowUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val opened = mutableListOf<String>()

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(links: LinkContext = LinkContext(outsideContent = false), content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    CompositionLocalProvider(LocalLinkContext provides links.copy(openWebPage = { url -> opened += url })) { content() }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun source(n: Int) = WebSource("https://site$n.example/page", "site$n.example", "Page $n")

    @Test
    fun `no sources, no row`() {
        show { SourcesRow(emptyList(), "r") }
        compose.onAllNodes(hasContentDescription("Sources", substring = true)).assertCountEquals(0)
    }

    @Test
    fun `up to three show at once under one Sources heading`() {
        show { SourcesRow((1..3).map(::source), "r") }
        val heading = compose.onNode(hasContentDescription("Sources, 3 pages")).fetchSemanticsNode()
        assertTrue(heading.config.contains(SemanticsProperties.Heading))
        (1..3).forEach { compose.onAllNodes(hasContentDescription("Open Page $it, site$it.example") and hasClickAction()).assertCountEquals(1) }
    }

    @Test
    fun `one page says page, and a page without a title shows its address`() {
        show { SourcesRow(listOf(WebSource("https://www.example.com/docs/intro/", "example.com", null)), "r") }
        compose.onNode(hasContentDescription("Sources, 1 page")).assertExists()
        compose.onNode(hasContentDescription("Open example.com/docs/intro, example.com") and hasClickAction()).assertExists()
    }

    @Test
    fun `more than three fold to a count that opens and closes the list`() {
        show { SourcesRow((1..5).map(::source), "r") }
        compose.onNodeWithText("5 sources").assertExists()
        val header = compose.onNode(hasContentDescription("Sources, 5 pages") and hasClickAction())
        assertEquals("Collapsed", header.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        compose.onAllNodes(hasContentDescription("Open Page 1", substring = true)).assertCountEquals(0)

        header.performClick()
        compose.waitForIdle()
        assertEquals("Expanded", header.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        (1..5).forEach { compose.onAllNodes(hasContentDescription("Open Page $it", substring = true)).assertCountEquals(1) }

        header.performClick()
        compose.waitForIdle()
        compose.onAllNodes(hasContentDescription("Open Page 5", substring = true)).assertCountEquals(0)
    }

    @Test
    fun `a tap opens the page in Locus's browser when the link check lets it`() {
        show { SourcesRow(listOf(source(1)), "r") }
        compose.onNode(hasContentDescription("Open Page 1, site1.example")).performClick()
        compose.waitForIdle()
        assertEquals(listOf("https://site1.example/page"), opened)
    }

    @Test
    fun `after outside content, a site the user didn't name asks first, and Open then opens it`() {
        show(LinkContext(outsideContent = true)) { SourcesRow(listOf(source(1)), "r") }
        compose.onNode(hasContentDescription("Open Page 1, site1.example")).performClick()
        compose.waitForIdle()
        assertTrue(opened.isEmpty(), "nothing opens before the user says so")
        compose.onNodeWithText("Open").performClick()
        compose.waitForIdle()
        assertEquals(listOf("https://site1.example/page"), opened)
    }

    @Test
    fun `a long query asks first even from a named site`() {
        val long = WebSource("https://named.example/s?" + "q=".padEnd(80, 'x'), "named.example", "Search")
        show(LinkContext(outsideContent = true, namedHosts = setOf("named.example"))) { SourcesRow(listOf(long), "r") }
        compose.onNode(hasContentDescription("Open Search, named.example")).performClick()
        compose.waitForIdle()
        assertTrue(opened.isEmpty())
        compose.onNodeWithText("Open").assertExists()
    }
}
