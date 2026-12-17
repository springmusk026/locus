package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.model.FixRequest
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

/** "Fix with …" (docs/design/fix-with-agent.md): its words, where it shows, and that a tap only hands the request over. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FixWithAgentButtonTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val asked = mutableListOf<FixRequest>()
    private var refreshed = 0
    private val agent = MutableStateFlow<String?>("Codex")
    private val request = FixRequest(FixRequest.Kind.SERVICE, "web: Crashed", command = "python app.py", exitCode = 1, serviceId = "web")

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(provided: Boolean = true, content: @Composable () -> Unit) {
        val links = FixWithAgentLinks(agent, refresh = { refreshed++ }, locusFor = setOf(FixRequest.Kind.LINUX_SETUP), fix = { asked += it })
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { if (provided) ProvideFixWithAgent(links, content) else content() } }
        }
    }

    @Test
    fun `with an agent ready it names the agent, and a tap hands over the request once`() {
        show { FixWithAgentButton(FixRequest.Kind.SERVICE, { request }) }
        compose.onNodeWithText("Fix with Codex").performClick()
        assertEquals(listOf(request), asked)
        assertEquals(1, refreshed)
    }

    @Test
    fun `with no agent ready it offers Locus`() {
        agent.value = null
        show { FixWithAgentButton(FixRequest.Kind.SERVICE, { request }) }
        compose.onNodeWithText("Ask Locus to fix it").performClick()
        assertEquals(listOf(request), asked)
    }

    @Test
    fun `the label follows the agent as it becomes ready`() {
        agent.value = null
        show { FixWithAgentButton(FixRequest.Kind.SERVICE, { request }) }
        compose.onNodeWithText("Ask Locus to fix it").assertExists()
        agent.value = "Claude Code"
        compose.onNodeWithText("Fix with Claude Code").assertExists()
    }

    @Test
    fun `where the app doesn't offer it, nothing shows`() {
        show(provided = false) { FixWithAgentButton(FixRequest.Kind.SERVICE, { request }) }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().size)
        assertEquals(emptyList(), asked)
    }

    @Test
    fun `the request is read on the tap, not before`() {
        var reads = 0
        show { FixWithAgentButton(FixRequest.Kind.SERVICE, { reads++; request }) }
        compose.waitForIdle()
        assertEquals(0, reads)
        compose.onNodeWithText("Fix with Codex").performClick()
        assertEquals(1, reads)
    }

    @Test
    fun `a failure of Linux itself says Locus even with an agent ready`() {
        show { FixWithAgentButton(FixRequest.Kind.LINUX_SETUP, { request }) }
        compose.onNodeWithText("Ask Locus to fix it").assertExists()
        compose.onNodeWithText("Fix with Codex").assertDoesNotExist()
    }
}
