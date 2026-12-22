package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.designsystem.accentFor
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/**
 * The steps card's "N failed" is text, so it takes the critical on-container shade: the raw critical
 * colour is under 4.5:1 on the light theme's card (#720).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StepsFailedChipTest {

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

    @Test
    fun `the failed count is in the critical on-container colour in the light theme`() = assertFailedColour(dark = false)

    @Test
    fun `the failed count is in the critical on-container colour in the dark theme`() = assertFailedColour(dark = true)

    private fun assertFailedColour(dark: Boolean) {
        var expected = Color.Unspecified
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = dark) {
                    expected = Locus.colors.onCriticalContainer
                    StepsCard(
                        firstKey = "m1:w1",
                        count = 3,
                        accents = listOf("web_search", "fetch_url", "write_file").map(::accentFor),
                        collapsible = true,
                        failed = 1,
                        anyRunning = false,
                        latestNote = null,
                        list = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("1 failed", useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertEquals(expected, layouts.single().layoutInput.style.color)
    }
}
