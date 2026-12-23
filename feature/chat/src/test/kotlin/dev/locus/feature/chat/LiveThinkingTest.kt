package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The live thinking row: its time, what TalkBack hears of it, and what it offers before anything of the thinking shows (#895). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LiveThinkingTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val compose = createComposeRule()

    // The rule starts its activity before any @Before, so the activity is registered in a rule around it.
    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        }
    }).around(compose)

    @Test
    fun `the time reads in seconds, then minutes`() {
        assertEquals(listOf("Thinking", "Thinking · 1s", "Thinking · 59s", "Thinking · 1m 0s", "Thinking · 62m 5s"), listOf(400L, 1_000, 59_999, 60_000, 3_725_000).map { thinkingLabel(context.resources, it) })
    }

    @Test
    fun `with nothing shown yet there is nothing to open, and TalkBack hears no seconds`() {
        var text by mutableStateOf("")
        // From when the thinking began, not from when the chat was opened.
        val since = System.currentTimeMillis() - 90_500
        compose.setContent { LocusTheme { LiveThinking({ text }, since, thoughtMs = null) } }
        compose.onNodeWithText("Thinking · 1m", substring = true).assertExists()
        val row = compose.onNodeWithContentDescription("Thinking").fetchSemanticsNode()
        assertNull(row.config.getOrNull(SemanticsProperties.LiveRegion))
        compose.onNode(hasClickAction()).assertDoesNotExist()

        text = "Compared both."
        compose.onNode(hasClickAction()).assertExists()
        compose.onNodeWithText("Compared both.").assertExists()
    }
}
