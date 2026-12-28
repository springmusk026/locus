package dev.locus.feature.chat.agents

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentMoves
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.AgentPlace
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.acp.MachineAgent
import dev.locus.core.data.acp.MachineAgentState
import dev.locus.core.data.acp.MoveFiles
import dev.locus.core.data.acp.MovePlan
import dev.locus.core.data.acp.MoveProblem
import dev.locus.core.data.acp.MoveRun
import dev.locus.core.designsystem.LocusTheme
import dev.locus.feature.chat.R
import kotlin.test.assertFalse
import kotlin.test.assertTrue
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
import org.robolectric.shadows.ShadowDialog

/** The review of "Continue on…" and the marks in both chats (docs/design/external-agents.md): what a press does, and when it can't. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h2400dp")
class ContinueOnUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val claude = AgentCatalog.find("claude-acp", emptyList())!!
    private val ready = ContinuePlan.Ready(MovePlan("THE NOTE", MoveFiles.SYNC_UP))
    private val request = AgentMoves.Request(AgentPlace("h1", null), "THE NOTE")
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val pressed = mutableListOf<Triple<String, Boolean, Boolean>>()

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false) { content() } } }
        compose.waitForIdle()
    }

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)

    private fun review(status: MachineAgentState.Status? = MachineAgentState.Status.READY, plan: ContinuePlan = ready, working: Boolean = false, run: MoveRun? = null) =
        ContinueReview(claude, "Mac mini", "~/locus/app", AgentThere(AgentPhoneStatus.READY, MachineAgentState(status)), null, working, 0, plan, run)

    private fun sheet(review: ContinueReview, onCancel: () -> Unit = {}) = show {
        var edited by remember { mutableStateOf<String?>(null) }
        ContinueOnSheet(review, ContinueActions(onContinue = { n, a, b -> pressed += Triple(n, a, b) }, onCancel = onCancel), edited) { edited = it }
    }

    @Test
    fun `the note goes as the user left it, and an empty one doesn't`() {
        sheet(review())
        compose.onNodeWithText("THE NOTE").performScrollTo().performTextReplacement("")
        compose.onNodeWithText(text(R.string.continue_on_go)).assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.continue_on_note_for, claude.name)).performTextReplacement("Mine")
        compose.onNodeWithText(text(R.string.continue_on_go)).performClick()
        assertEquals(listOf(Triple("Mine", false, false)), pressed)
    }

    /** The chat's own part, with [model] standing in for the app. */
    private fun host(model: FakeContinue, opened: MutableList<String>) {
        val chat = ExternalChatState(phase = ExternalPhase.Ready, transcript = ExternalTranscript(items = listOf(ExternalItem.User("u0", "Hi", 0)), next = 1))
        show {
            val open = rememberContinueOn("c1", chat, onOpenChat = { opened += it }, onOpenTerminal = {}, onOpenLinux = {}, model = model)
            TextButton(onClick = { open?.invoke() }) { Text("OPEN") }
        }
        compose.onNodeWithText("OPEN").performClick()
        compose.onNodeWithText(text(R.string.continue_on_next)).performClick()
    }

    @Test
    fun `an untouched note follows the chat, an edited one stays, also over an install, and goes to the picked place`() {
        val opened = mutableListOf<String>()
        val model = FakeContinue(claude)
        host(model, opened)
        model.plan.value = ready
        compose.onNodeWithText("THE NOTE").performScrollTo().assertIsDisplayed()
        model.plan.value = ContinuePlan.Ready(MovePlan("NEWER", MoveFiles.SYNC_UP))
        compose.onNodeWithText("NEWER").performScrollTo().performTextReplacement("Mine")
        model.plan.value = ContinuePlan.Ready(MovePlan("NEWEST", MoveFiles.SYNC_UP))
        model.machineInstall.value = AgentInstall(claude.id, 1, 1, "", hostId = "h1")
        compose.onNodeWithText("Mine").assertDoesNotExist()
        model.machineInstall.value = null
        compose.onNodeWithText("Mine").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.continue_on_go)).performClick()
        assertEquals(AgentMoves.Request(AgentPlace("h1", null), "Mine"), model.started.single())
        assertEquals(emptyList(), opened)
        // Done: the new chat opens once and the sheet is gone.
        model.run.value = MoveRun(model.started.single(), MoveRun.Step.SWITCHING, chatId = "c2")
        compose.waitForIdle()
        assertEquals(listOf("c2"), opened)
        compose.onNodeWithText(text(R.string.continue_on_go)).assertDoesNotExist()
        assertEquals(null, model.run.value)
    }

    @Test
    fun `it can't go on where the agent isn't ready`() {
        sheet(review(MachineAgentState.Status.NOT_INSTALLED))
        compose.onNodeWithText(text(R.string.continue_on_go)).assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.agents_machine_install, "Mac mini")).performScrollTo().assertIsEnabled()
    }

    @Test
    fun `a working agent is stopped only by a button that says so`() {
        sheet(review(working = true))
        compose.onNodeWithText(text(R.string.continue_on_stop_and_go)).performClick()
        assertEquals(1, pressed.size)
    }

    @Test
    fun `going on past an old agent that can't be reached is its own choice`() {
        sheet(review(run = MoveRun(request, MoveRun.Step.CHECKING, MoveProblem.OldAway("no route"))))
        compose.onNodeWithText(text(R.string.continue_on_go)).performClick()
        compose.onNodeWithText(text(R.string.continue_on_anyway)).performScrollTo().performClick()
        assertEquals(listOf(Triple("THE NOTE", false, false), Triple("THE NOTE", true, false)), pressed)
    }

    @Test
    fun `a message still going says so, and there's no way past it`() {
        sheet(review(run = MoveRun(request, MoveRun.Step.CHECKING, MoveProblem.Sending)))
        compose.onNodeWithText(text(R.string.continue_on_problem_sending)).assertExists()
        compose.onNodeWithText(text(R.string.continue_on_anyway)).assertDoesNotExist()
    }

    @Test
    fun `an agent that won't stop has no way past it`() {
        sheet(review(run = MoveRun(request, MoveRun.Step.STOPPING, MoveProblem.StillThere)))
        compose.onNodeWithText(text(R.string.continue_on_anyway)).assertDoesNotExist()
    }

    @Test
    fun `while it moves the button is Cancel, until the last step`() {
        var cancelled = 0
        var shown by mutableStateOf(review(run = MoveRun(request, MoveRun.Step.STOPPING)))
        show { ContinueOnSheet(shown, ContinueActions(onCancel = { cancelled++ })) }
        compose.onNodeWithText(text(R.string.agents_cancel)).performClick()
        assertEquals(1, cancelled)
        shown = review(run = MoveRun(request, MoveRun.Step.SWITCHING))
        compose.onNodeWithText(text(R.string.agents_cancel)).assertIsNotEnabled()
    }

    @Test
    fun `each chat's mark opens the other`() {
        val opened = mutableListOf<String>()
        var item by mutableStateOf(ExternalItem.Handoff("m1", "c2", from = false, machine = "Mac mini"))
        show { HandoffLine(item, claude.name) { opened += it } }
        compose.onNodeWithText(text(R.string.continue_on_to_title, "Mac mini")).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.continue_on_open_new)).performClick()
        item = ExternalItem.Handoff("m1", "c1", from = true, note = "THE NOTE")
        compose.onNodeWithText(text(R.string.continue_on_note)).performClick()
        compose.onNodeWithText("THE NOTE").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.continue_on_open_old)).performClick()
        assertEquals(listOf("c2", "c1"), opened)
    }

    /** A few frames after the sheet closed: it's still sliding away. */
    private fun leaving() {
        repeat(4) { compose.mainClock.advanceTimeByFrame() }
        assertTrue(ShadowDialog.getLatestDialog().isShowing, "still on its way out")
    }

    private fun shows(text: String) = compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `moved, the review slides away as it was, not asking to continue again`() {
        val opened = mutableListOf<String>()
        val model = FakeContinue(claude)
        host(model, opened)
        model.plan.value = ready
        model.run.value = MoveRun(request, MoveRun.Step.SWITCHING)
        compose.onNodeWithText(text(R.string.agents_cancel)).assertExists()
        compose.mainClock.autoAdvance = false
        scenario!!.onActivity { model.run.value = MoveRun(request, MoveRun.Step.SWITCHING, chatId = "c2") }
        leaving()
        assertEquals(listOf("c2"), opened)
        assertEquals(null, model.run.value)
        assertTrue(shows(text(R.string.agents_cancel)))
        assertFalse(shows(text(R.string.continue_on_go)))
    }

    @Test
    fun `signed in, the chat's sheet slides away saying so, not starting again`() {
        var signIn by mutableStateOf<AgentSignIn?>(AgentSignIn(claude.id, AgentSignIn.Phase.SignedIn))
        var open by mutableStateOf(true)
        val actions = ExternalChatActions(signIn = SignInActions(onSignedIn = { signIn = null }))
        compose.mainClock.autoAdvance = false
        show { ChatSheets(ExternalChatHeader("Fix the build", claude, ExternalWhere.Phone("app")), ExternalChatState(), null, signIn, actions, signInOpen = open, outputOpen = false, onCloseSignIn = { open = false }, onCloseOutput = {}) }
        compose.mainClock.advanceTimeUntil(10_000) { !open }
        leaving()
        assertEquals(null, signIn)
        assertTrue(shows(text(R.string.signin_done_title, claude.name)))
        assertFalse(shows(text(R.string.signin_starting, claude.name)))
    }
}

private class FakeContinue(spec: ExternalAgentSpec) : ContinueModel {
    private val where = AgentWhere(listOf(AgentMachine("h1", "Mac mini", "/Users/sam/app")), states = mapOf(MachineAgent(spec.id, "h1") to MachineAgentState(MachineAgentState.Status.READY)))
    override val places = MutableStateFlow<ContinuePlaces?>(ContinuePlaces(AgentRow(spec, AgentPhoneStatus.READY), where, placeOptions(where, null), null, AgentPlace.PHONE, denied = false))
    override val run = MutableStateFlow<MoveRun?>(null)
    override val plan = MutableStateFlow<ContinuePlan>(ContinuePlan.Loading)
    override val signIn = MutableStateFlow<AgentSignIn?>(null)
    override val phoneInstall = MutableStateFlow<AgentInstall?>(null)
    override val machineInstall = MutableStateFlow<AgentInstall?>(null)
    val started = mutableListOf<AgentMoves.Request>()

    override fun plan(place: AgentPlace, fresh: Boolean) = Unit
    override fun check(hostId: String) = Unit
    override fun install(hostId: String?) = Unit
    override fun cancelInstall(hostId: String?) = Unit
    override fun dismissInstall(hostId: String?) = Unit
    override fun signInActions(hostId: String?, close: () -> Unit, onTerminal: (String) -> Unit) = SignInActions()
    override fun start(request: AgentMoves.Request) { started += request }
    override fun cancel() = Unit
    override fun seen() { run.value = null }
}
