package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.agent.SubagentView
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.AppSettings
import dev.locus.core.model.SubagentStatus
import dev.locus.core.screenshot.PrivateComposable
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals

/**
 * A working helper's transcript at 200 % font on a 360dp phone (#547): its live step gives way, so
 * Steer and Stop keep their words on one line instead of breaking a letter per line.
 */
@RunWith(RobolectricTestRunner::class)
// Native graphics, so text has its real width (the legacy mode measures it as nothing).
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class HelperLargeFontTest {

    @get:Rule val compose = createEmptyComposeRule()

    @get:Rule val main = MainDispatcherRule()

    private val scope = CoroutineScope(SupervisorJob())
    private val graph = TestGraph(scope, AppSettings())
    private var scenario: ActivityScenario<ComponentActivity>? = null

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
        RuntimeEnvironment.setFontScale(1f)
        scope.cancel()
    }

    @Test
    fun `a running helper's Steer and Stop stay on one line at 200 percent font`() {
        val running = SubagentView(
            "h1", "Researcher #1", "researcher", "google/gemini-3-pro", "OpenRouter", "https://openrouter.ai/api/v1",
            SubagentStatus.RUNNING, 2, "fetch_url", 15_030, false, false,
        )
        RuntimeEnvironment.setFontScale(2f)
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    PrivateComposable("dev.locus.feature.chat.SubagentRowKt", "SubagentTranscriptSheet", running, "Read the docs", graph.subagents, null, null, {}, {})
                }
            }
        }
        compose.waitForIdle()
        assertEquals(1, compose.onNodeWithText("Stop", useUnmergedTree = true).textLayout().lineCount, "Stop")
        assertEquals(1, compose.onNodeWithText("Steer", useUnmergedTree = true).textLayout().lineCount, "Steer")
    }

    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        return layouts.single()
    }
}
