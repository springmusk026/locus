package dev.locus.feature.chat.agents

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.designsystem.LocusTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The Agents screen before its first state (#550): a loading state, not a card with only "Add a custom
 * agent" that the real agents then push down.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class AgentsLoadingUiTest {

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

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { content() } }
        }
        compose.waitForIdle()
    }

    @Test
    fun `before the first state the screen shows no agents list and no Add a custom agent`() {
        show { AgentsScreen(AgentsUiState(loaded = false), null, null, AgentsActions()) }
        compose.onNodeWithText("Add a custom agent").assertDoesNotExist()
        compose.onNodeWithText("Agents").assertDoesNotExist()
        compose.onNodeWithText("Coding agents").assertExists()
    }

    @Test
    fun `once loaded the agents and Add a custom agent show`() {
        val claude = AgentCatalog.find("claude-acp", emptyList())!!
        show { AgentsScreen(AgentsUiState(agents = listOf(AgentRow(claude, AgentPhoneStatus.READY)), loaded = true), null, null, AgentsActions()) }
        compose.onNodeWithText("Add a custom agent").assertExists()
        compose.onNodeWithText(claude.name).assertExists()
    }
}
