package dev.locus.feature.chat.agents

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalCutOff
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.designsystem.LocusTheme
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
 * The banner of a turn the SSH connection dropped in, and the reconnecting line (docs/design/external-agents.md, "When
 * the SSH connection drops"): their buttons reach the chat's actions, and the line's Cancel is Stop.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ExternalCutOffUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val header = ExternalChatHeader("Why is the build slow?", AgentCatalog.builtIn.first { it.id == "codex-acp" }, ExternalWhere.Ssh("h1", "mac-mini", "/Users/sam/app"))

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(state: ExternalChatState, actions: ExternalChatActions) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { Column { PhaseBanner(header, state, actions) } } }
        }
        compose.waitForIdle()
    }

    @Test
    fun `Send again and Dismiss reach the session's actions`() {
        val taps = mutableListOf<String>()
        val actions = ExternalChatActions(cutOff = CutOffActions(onSendAgain = { taps += "again" }, onDismiss = { taps += "dismiss" }))
        show(ExternalChatState(phase = ExternalPhase.Ready, cutOff = ExternalCutOff("Fix the build")), actions)
        compose.onNodeWithText("The connection dropped during this turn").assertExists()
        compose.onNodeWithText("Codex may have done part of it. Check what it did above before you send it again, so nothing runs twice.").assertExists()
        compose.onNodeWithText("Send again").performClick()
        compose.onNodeWithText("Dismiss").performClick()
        assertEquals(listOf("again", "dismiss"), taps)
    }

    @Test
    fun `reconnecting names the machine and Cancel stops it`() {
        var stopped = 0
        show(ExternalChatState(phase = ExternalPhase.Connecting(ExternalPhase.Connecting.Step.RECONNECTING)), ExternalChatActions(onStop = { stopped++ }))
        compose.onNodeWithText("Reconnecting to mac-mini…", substring = true).assertExists()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(1, stopped)
    }
}
