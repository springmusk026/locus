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
import dev.locus.core.data.acp.AcpToolCall
import dev.locus.core.data.acp.AcpToolContent
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.core.data.acp.AcpToolStatus
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.acp.ModeTrouble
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

/** Codex on the phone, where its own sandbox can't start (#880): the update offered, and a stopped command explained. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ExternalModeTroubleUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val header = ExternalChatHeader("Run pwd", AgentCatalog.builtIn.first { it.id == "codex-acp" }, ExternalWhere.Phone("projects/app"))

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { Column { content() } } }
        }
        compose.waitForIdle()
    }

    private val stopped = ExternalTranscript(
        items = listOf(
            ExternalItem.User("u0", "Run pwd", 0),
            ExternalItem.Tool("c1", AcpToolCall("t1", "pwd", AcpToolKind.EXECUTE, AcpToolStatus.FAILED, listOf(AcpToolContent.Text("error building bubblewrap command: cannot establish app-server socket mount isolation")))),
        ),
        next = 2,
    )

    private fun chat(header: ExternalChatHeader, state: ExternalChatState) = show { ExternalChatScreen(header, true, state, emptyMap(), null, ExternalChatActions()) }

    @Test
    fun `an older Codex offers its update, which installs it`() {
        var installs = 0
        show { PhaseBanner(header, ExternalChatState(phase = ExternalPhase.Ready, modeTrouble = ModeTrouble.OUTDATED), ExternalChatActions(onInstall = { installs++ })) }
        compose.onNodeWithText("Update Codex to run commands").assertExists()
        compose.onNodeWithText("Update").performClick()
        assertEquals(1, installs)
    }

    @Test
    fun `a Codex that may not use Host sandbox says so, without an update that wouldn't help`() {
        show { PhaseBanner(header, ExternalChatState(phase = ExternalPhase.Ready, modeTrouble = ModeTrouble.NOT_ALLOWED), ExternalChatActions()) }
        compose.onNodeWithText("Codex can't run commands here").assertExists()
        compose.onNodeWithText("Update").assertDoesNotExist()
    }

    @Test
    fun `a command the sandbox stopped is explained under it, with the update while it's needed`() {
        chat(header, ExternalChatState(phase = ExternalPhase.Ready, transcript = stopped, modeTrouble = ModeTrouble.OUTDATED))
        compose.onNodeWithText("This command didn't run: the sandbox built into Codex can't run on this phone. Update Codex to run commands without it.").assertExists()
    }

    @Test
    fun `once updated, an old failure is explained without asking for the update`() {
        chat(header, ExternalChatState(phase = ExternalPhase.Ready, transcript = stopped))
        compose.onNodeWithText("This command didn't run: the sandbox built into Codex can't run on this phone.").assertExists()
    }

    @Test
    fun `a review command that wasn't sent says why, and how to ask instead`() {
        val t = ExternalTranscript(items = listOf(ExternalItem.User("u0", "/review", 0), ExternalItem.Notice("n1", ExternalItem.Notice.Kind.REVIEW_NOT_SENT)), next = 2)
        chat(header, ExternalChatState(phase = ExternalPhase.Ready, transcript = t))
        compose.onNodeWithText("because on this phone it would run commands without asking you. Ask for a review in your own words instead", substring = true).assertExists()
    }

    @Test
    fun `on a computer the same words are Codex's own business`() {
        chat(header.copy(where = ExternalWhere.Ssh("h1", "mac-mini", "/Users/sam/app")), ExternalChatState(phase = ExternalPhase.Ready, transcript = stopped))
        compose.onNodeWithText("This command didn't run", substring = true).assertDoesNotExist()
    }
}
