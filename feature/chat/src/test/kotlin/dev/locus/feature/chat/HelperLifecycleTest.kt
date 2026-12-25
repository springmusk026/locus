package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.agent.SubagentView
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.designsystem.ProvideSettingsLinks
import dev.locus.core.model.AppSettings
import dev.locus.core.model.HelperStop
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A helper's transcript reads its chat only while the screen is started (#719): behind another screen, or with the
 * app in the background, it stops watching the database. Before, it kept reading at every write to any chat.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HelperLifecycleTest {

    @get:Rule val compose = createEmptyComposeRule()

    @get:Rule val main = MainDispatcherRule()

    private val scope = CoroutineScope(SupervisorJob())
    private val graph = TestGraph(scope, AppSettings())
    private var scenario: ActivityScenario<ComponentActivity>? = null

    /** A screen's lifecycle the test moves by hand. */
    private class Screen : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
        scope.cancel()
    }

    @Test
    fun `a helper's transcript isn't read while its screen is stopped, and is once it starts`() {
        val helper = SubagentView(
            "h1", "Researcher #1", "researcher", "test-model", "Scripted", "https://example.invalid",
            SubagentStatus.COMPLETED, 2, null, 1_000, false, false,
        )
        val screen = Screen().apply { registry.currentState = Lifecycle.State.CREATED }
        val before = graph.database.versionReads
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides screen) {
                    LocusTheme(darkTheme = false) {
                        PrivateComposable("dev.locus.feature.chat.SubagentRowKt", "SubagentTranscriptSheet", helper, "Read the docs", graph.subagents, null, null, {}, {})
                    }
                }
            }
        }
        compose.waitForIdle()
        assertEquals(0, graph.database.versionReads - before, "stopped: nothing reads the helper's chat")

        screen.registry.currentState = Lifecycle.State.RESUMED
        compose.waitForIdle()
        assertTrue(graph.database.versionReads - before > 0, "started: the transcript is read")
    }

    /** The note about the time limit names its settings page: the button closes the sheet, then opens it (#901). */
    @Test
    fun `a timed out helper's note opens Settings on Agent, and closes the sheet first`() {
        val helper = SubagentView(
            "h1", "Researcher #1", "researcher", "test-model", "Scripted", "https://example.invalid",
            SubagentStatus.PARTIAL, 2, null, 1_000, false, false, stop = HelperStop.TIMEOUT, partial = true,
        )
        val done = mutableListOf<String>()
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    ProvideSettingsLinks({ page -> done += page.name }) {
                        PrivateComposable(
                            "dev.locus.feature.chat.SubagentRowKt", "SubagentTranscriptSheet", helper, "Read the docs", graph.subagents,
                            partialNote(HelperStop.TIMEOUT), partialNoteSettings(HelperStop.TIMEOUT), {}, { done += "closed" },
                        )
                    }
                }
            }
        }
        compose.onNodeWithText("Open Agent").performClick()
        compose.waitForIdle()
        assertEquals(listOf("closed", "Agent"), done)
        assertEquals(null, partialNoteSettings(HelperStop.TOKEN_BUDGET))
    }
}
