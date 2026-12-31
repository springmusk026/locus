package dev.locus.core.ui

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ToolRisk
import kotlin.test.assertEquals
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** An answer counts once its card has stood still for half a second, and only for the request it was given on (docs/design/approvals-waiting.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class StillCardTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val calls = mutableListOf<String>()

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
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false) { content() } } }
        compose.waitForIdle()
    }

    private fun request(id: String) = ApprovalRequest("c", id, "run_command", ToolRisk.EXECUTE, "Run: step $id", """{"command":"step $id"}""", flags = emptySet())

    @Composable
    private fun Card(request: ApprovalRequest, pinned: Boolean) =
        ApprovalCard(request, { key, yes -> calls += "${key.substringAfter('/')}:$yes" }, { _, _ -> }, pinned = pinned)

    private fun centre(text: String): Offset {
        val b = compose.onAllNodes(hasText(text)).onFirst().getUnclippedBoundsInRoot()
        return Offset((b.left + b.right).value / 2, (b.top + b.bottom).value / 2)
    }

    private fun press(at: Offset) {
        compose.onAllNodes(isRoot()).onFirst().performTouchInput { down(at) }
        compose.waitForIdle()
    }

    private fun lift() {
        compose.onAllNodes(isRoot()).onFirst().performTouchInput { up() }
        compose.waitForIdle()
    }

    private fun tap(at: Offset) {
        press(at)
        lift()
    }

    private fun pass(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    private fun newCardWaits(pinned: Boolean) {
        var shown by mutableStateOf(request("a"))
        show { Box(Modifier.heightIn(max = 500.dp)) { Card(shown, pinned) } }
        val allow = centre("Allow")
        val deny = centre("Deny")
        compose.onNodeWithText("Allow").assertIsEnabled()
        tap(allow)
        tap(deny)
        assertEquals(emptyList(), calls)
        pass(600)
        tap(allow)
        assertEquals(listOf("a:true"), calls)
        // The next one stands where this one stood.
        shown = request("b")
        compose.waitForIdle()
        assertEquals(allow, centre("Allow"))
        pass(300)
        tap(allow)
        tap(deny)
        assertEquals(listOf("a:true"), calls)
        pass(300)
        tap(deny)
        assertEquals(listOf("a:true", "b:false"), calls)
    }

    @Test
    fun `a card that comes in, or follows another in its place, is answered after half a second`() = newCardWaits(pinned = false)

    @Test
    fun `in the chat's dock too`() = newCardWaits(pinned = true)

    @Test
    fun `a card that moves up because the one above it left waits again`() {
        var asks by mutableStateOf(listOf("a", "b", "c").map(::request))
        show { Column { asks.forEach { key(it.key) { Card(it, pinned = false) } } } }
        pass(600)
        val allow = centre("Allow")
        tap(allow)
        assertEquals(listOf("a:true"), calls)
        asks = asks.drop(1)
        compose.waitForIdle()
        pass(100)
        tap(allow)
        assertEquals(listOf("a:true"), calls)
        pass(500)
        tap(allow)
        assertEquals(listOf("a:true", "b:true"), calls)
    }

    @Test
    fun `a card that only grows is still the same one, and is answered at once`() {
        show { Column { Card(request("a"), pinned = false) } }
        pass(600)
        tap(centre("Details"))
        tap(centre("Allow"))
        assertEquals(listOf("a:true"), calls)
    }

    @Test
    fun `a card that went away in small steps, as scrolled by hand, waits as well`() {
        val list = ScrollState(0)
        show { Column(Modifier.height(400.dp).verticalScroll(list)) { Spacer(Modifier.height(100.dp)); Card(request("a"), pinned = false); Spacer(Modifier.height(600.dp)) } }
        pass(600)
        val before = centre("Allow")
        repeat(12) {
            scenario!!.onActivity { list.dispatchRawDelta(6f) }
            compose.waitForIdle()
        }
        val allow = centre("Allow")
        assertEquals(72f, before.y - allow.y)
        tap(allow)
        assertEquals(emptyList(), calls)
        pass(600)
        tap(allow)
        assertEquals(listOf("a:true"), calls)
    }

    private fun heldPress(pinned: Boolean) {
        var shown by mutableStateOf(request("a"))
        show { Box(Modifier.heightIn(max = 500.dp)) { Card(shown, pinned) } }
        pass(600)
        val allow = centre("Allow")
        press(allow)
        shown = request("b")
        compose.waitForIdle()
        pass(600)
        lift()
        assertEquals(emptyList(), calls)
        tap(allow)
        assertEquals(listOf("b:true"), calls)
    }

    @Test
    fun `a press belongs to the request it began on`() = heldPress(pinned = false)

    @Test
    fun `a press belongs to the request it began on, in the dock too`() = heldPress(pinned = true)

    @Test
    fun `a press that began before the card stood still doesn't count when it ends`() {
        show { Column { Card(request("a"), pinned = false) } }
        press(centre("Allow"))
        pass(600)
        lift()
        assertEquals(emptyList(), calls)
    }

    @Test
    fun `a screen reader and a keyboard answer after the same wait`() {
        var shown by mutableStateOf(request("a"))
        var input: InputModeManager? = null
        show { input = LocalInputModeManager.current; Column { Card(shown, pinned = false) } }
        // Buttons take the focus only while keys are used.
        compose.runOnUiThread { input!!.requestInputMode(InputMode.Keyboard) }
        val menu = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
        val allow = { menu.fetchSemanticsNode().config[SemanticsActions.CustomActions].first { it.label == "Allow" }.let { compose.runOnUiThread { it.action() } } }
        allow()
        compose.onNodeWithText("Allow").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(emptyList(), calls)
        pass(600)
        allow()
        compose.onNodeWithText("Allow").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf("a:true", "a:true"), calls)
        shown = request("b")
        compose.waitForIdle()
        pass(600)
        compose.onNodeWithText("Allow").requestFocus()
        compose.onNodeWithText("Allow").performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertEquals(listOf("a:true", "a:true", "b:true"), calls)
    }

    @Test
    fun `a question that follows another in its place is answered after half a second`() {
        var shown by mutableStateOf(UserQuestion("c", "q1", "Which branch?", options = listOf("main", "next")))
        show { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopStart) { QuestionCard(shown, { key, answer -> calls += "${key.substringAfter('/')}:${answer.chosen}" }) } }
        pass(600)
        val main = centre("main")
        tap(main)
        shown = UserQuestion("c", "q2", "Which branch?", options = listOf("main", "next"))
        compose.waitForIdle()
        pass(200)
        tap(main)
        assertEquals(listOf("q1:[main]"), calls)
        pass(400)
        tap(main)
        assertEquals(listOf("q1:[main]", "q2:[main]"), calls)
    }

    @Test
    fun `picks sent for one question never go to the next`() {
        var shown by mutableStateOf(UserQuestion("c", "q1", "Which?", options = listOf("one", "two"), multi = true))
        show { QuestionCard(shown, { key, answer -> calls += "${key.substringAfter('/')}:${answer.chosen}" }) }
        pass(600)
        tap(centre("one"))
        press(centre("Send"))
        shown = UserQuestion("c", "q2", "Which?", options = listOf("one", "two"), multi = true)
        compose.waitForIdle()
        pass(600)
        lift()
        assertEquals(emptyList(), calls)
    }

    @Test
    fun `a card with a new one under it hasn't moved, and is answered at once`() {
        var more by mutableStateOf(false)
        show {
            Column {
                Card(request("a"), pinned = false)
                if (more) Card(request("b"), pinned = false)
                Spacer(Modifier.fillMaxWidth().height(4.dp))
            }
        }
        pass(600)
        val allow = centre("Allow")
        more = true
        compose.waitForIdle()
        tap(allow)
        assertEquals(listOf("a:true"), calls)
    }
}
