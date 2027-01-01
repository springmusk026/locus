package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.agent.RunState
import dev.locus.core.designsystem.LocusTheme
import dev.locus.feature.chat.agents.ExternalChatActions
import dev.locus.feature.chat.agents.ExternalChatHeader
import dev.locus.feature.chat.agents.ExternalChatScreen
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertTrue

/**
 * With the keyboard up, every chat's composer sits above it and above the navigation bar: `BottomDock`
 * takes the window insets itself (Locus is edge to edge, and a Scaffold's bottom bar gets none). The
 * coding agents' chat once had a bare dock, so its composer stayed behind the keyboard.
 */
@RunWith(RobolectricTestRunner::class)
// mdpi: a pixel is a dp, so the insets below read as dp.
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class DockInsetsTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private var host: View? = null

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
            // As MainActivity's enableEdgeToEdge: the window doesn't fit the system bars, the app pads for them.
            WindowCompat.setDecorFitsSystemWindows(it.window, false)
            it.setContent {
                host = LocalView.current
                LocusTheme(darkTheme = false) { content() }
            }
        }
        compose.waitForIdle()
    }

    /** The keyboard comes up: [KEYBOARD] tall, over a [NAV_BAR] navigation bar. */
    private fun raiseKeyboard() {
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, NAV_BAR.value.toInt()))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, KEYBOARD.value.toInt()))
            .setVisible(WindowInsetsCompat.Type.ime(), true)
            .build()
        scenario!!.onActivity { ViewCompat.dispatchApplyWindowInsets(host!!, insets) }
        compose.waitForIdle()
    }

    private fun composerBottom(): Dp = compose.onNodeWithTag(COMPOSER_TAG).getUnclippedBoundsInRoot().bottom

    private fun screen(): Dp = compose.onRoot().getUnclippedBoundsInRoot().bottom

    private fun assertAboveKeyboard(where: String) {
        val bottom = composerBottom()
        assertTrue(bottom <= screen() - KEYBOARD, "$where: the composer ends at $bottom, under the keyboard's top at ${screen() - KEYBOARD}")
    }

    @Test
    fun `a coding agent's composer rises above the keyboard`() {
        val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
        val header = ExternalChatHeader("Port the API routes", claude, ExternalWhere.Phone("projects/garden-app"))
        show { ExternalChatScreen(header, true, ExternalChatState(phase = ExternalPhase.Ready), emptyMap(), null, ExternalChatActions()) }
        raiseKeyboard()
        assertAboveKeyboard("coding agent chat")
    }

    @Test
    fun `a Locus chat's composer rises above the keyboard`() {
        show {
            ChatScreen(
                state = Fx.state(Fx.conversation, title = "Plant photos"),
                onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
            )
        }
        raiseKeyboard()
        assertAboveKeyboard("Locus chat")
    }

    @Test
    fun `without the keyboard the composer clears the navigation bar, and only once`() {
        val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
        val header = ExternalChatHeader("Port the API routes", claude, ExternalWhere.Phone("projects/garden-app"))
        show { ExternalChatScreen(header, true, ExternalChatState(phase = ExternalPhase.Ready), emptyMap(), null, ExternalChatActions()) }
        val before = composerBottom()
        val nav = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, NAV_BAR.value.toInt())).build()
        scenario!!.onActivity { ViewCompat.dispatchApplyWindowInsets(host!!, nav) }
        compose.waitForIdle()
        val after = composerBottom()
        // Lifted by the bar exactly once: not left under it, and not padded for it twice.
        val moved = before - after
        assertTrue(moved >= NAV_BAR - 1.dp && moved <= NAV_BAR + 1.dp, "the composer moved $moved for a $NAV_BAR navigation bar")
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun `while a reply is read aloud, over the keyboard, a tall approval leaves the composer its height`() {
        var waiting by mutableStateOf(false)
        val bar = ReadAloudBarState("Trip to Lisbon", paragraph = 3, paragraphs = 12)
        show {
            ReadAloudFrame(bar, ReadAloudBarActions()) {
                ChatScreen(
                    state = Fx.state(Fx.conversation, run = if (waiting) RunState(running = true, approvals = listOf(TallApproval)) else RunState()),
                    onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
                )
            }
        }
        raiseKeyboard()
        fun height() = compose.onNodeWithTag(COMPOSER_TAG).getUnclippedBoundsInRoot().let { it.bottom - it.top }
        val alone = height()
        waiting = true
        compose.waitForIdle()
        assertTrue(height() >= alone, "the composer is squeezed from $alone to ${height()}")
        assertAboveKeyboard("with an approval")
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun `the reading bar makes way for a keyboard on a low screen, and is back after it`() {
        show { ReadAloudFrame(ReadAloudBarState("Trip to Lisbon", paragraph = 3, paragraphs = 12), ReadAloudBarActions()) {} }
        compose.onNodeWithContentDescription("Stop reading aloud").assertExists()
        raiseKeyboard()
        compose.onNodeWithContentDescription("Stop reading aloud").assertDoesNotExist()
        scenario!!.onActivity { ViewCompat.dispatchApplyWindowInsets(host!!, WindowInsetsCompat.Builder().build()) }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Stop reading aloud").assertExists()
    }

    private companion object {
        val KEYBOARD = 300.dp
        val NAV_BAR = 48.dp
    }
}
