package dev.locus.core.ui

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.usage.LimitHeadline
import dev.locus.core.designsystem.LocusTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** The links to Usage & limits (docs/design/usage-limits.md, "Ways in"): what each says and opens, and that none shows without the app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class UsageLinksTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val opened = mutableListOf<UsageTarget>()

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private val headline = MutableStateFlow<LimitHeadline?>(null)
    private val near = MutableStateFlow<LimitHeadline?>(null)
    private val links = UsageLinks({ opened += it }, headline, { near }, { _, limit, _ -> "${limit.name} limit reached" })

    private fun show(links: UsageLinks?, content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { if (links == null) content() else ProvideUsageLinks(links, content) } }
        }
        compose.waitForIdle()
    }

    @Test
    fun `the Settings row says what the page holds, then the tightest limit once one is known`() {
        show(links) { UsageLimitsRow() }
        compose.onNodeWithText("Balances, rate limits and coding agents' plans", useUnmergedTree = true).assertExists()
        headline.value = LimitHeadline.Reached("OpenRouter", null)
        compose.waitForIdle()
        compose.onNodeWithText("OpenRouter limit reached", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Usage & limits").performClick()
        assertEquals(listOf(UsageTarget()), opened)
    }

    @Test
    fun `the model picker's line shows only for a limit near or reached, and opens the page at that provider`() {
        val order = mutableListOf<String>()
        show(UsageLinks({ opened += it; order += "open" }, headline, { near }, links.words)) { NearLimitLink("or", beforeOpen = { order += "close" }) }
        compose.onNodeWithContentDescription("Usage & limits").assertDoesNotExist()
        near.value = LimitHeadline.Reached("OpenRouter", null)
        compose.waitForIdle()
        compose.onNodeWithText("OpenRouter limit reached").assertExists()
        compose.onNodeWithContentDescription("Usage & limits").performClick()
        assertEquals(listOf(UsageTarget(providerId = "or")), opened)
        assertEquals(listOf("close", "open"), order)
    }

    @Test
    fun `nothing shows where the app provides no page`() {
        show(null) {
            UsageLimitsRow()
            UsageAction(UsageTarget())
            UsageLink(UsageTarget())
            NearLimitLink("or")
        }
        compose.onAllNodesWithText("Usage & limits").assertCountEquals(0)
    }
}
