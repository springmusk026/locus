package dev.locus.core.ui

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.ApprovalAnswer
import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.ApprovalScope
import dev.locus.core.agent.CallMachine
import dev.locus.core.agent.CallPlace
import dev.locus.core.agent.RememberOffer
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.ToolRisk
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** How long to allow it, and that a yes counts only for what was in view (docs/design/remembered-approvals.md, "Choices on the card"). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h640dp")
class ApprovalAnswersTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val calls = mutableListOf<String>()
    private var shown by mutableStateOf(request())

    private var keyboardOpen = true
    private val keyboard = object : SoftwareKeyboardController {
        override fun show() { keyboardOpen = true }
        override fun hide() { keyboardOpen = false }
    }

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun request(always: Boolean = true, callId: String = "t1", command: String = "npm test", place: CallPlace? = null) = ApprovalRequest(
        conversationId = "c", callId = callId, toolName = "run_command", risk = ToolRisk.EXECUTE, summary = "Run: $command",
        argumentsJson = """{"command":"${command.replace("\n", "\\n")}"}""",
        remember = RememberOffer(ApprovalScope("run_command", ApprovalScopeKind.COMMAND, "npm test", "npm test"), always),
        flags = emptySet(), place = place,
    )

    private fun show(pinned: Boolean = false, height: Dp = 500.dp, direction: LayoutDirection = LayoutDirection.Ltr, onDetails: (() -> Unit)? = null) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    CompositionLocalProvider(LocalLayoutDirection provides direction, LocalSoftwareKeyboardController provides keyboard) {
                        Box(if (pinned) Modifier.heightIn(max = height) else Modifier) {
                            ApprovalCard(
                                shown,
                                onAnswer = { key, allowed -> calls += "answer:$key:$allowed" },
                                onRemember = { key, answer -> calls += "remember:$key:$answer" },
                                pinned = pinned,
                                onDetails = onDetails,
                            )
                        }
                    }
                }
            }
        }
        still()
    }

    /** Until the card has stood still long enough to be answered ([StillCard]). */
    private fun still() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
    }

    private fun tap(text: String) {
        compose.onNodeWithText(text).performClick()
        still()
    }

    private fun titleActions(): List<String> =
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)).fetchSemanticsNode().config[SemanticsActions.CustomActions].map { it.label }

    @Test
    fun `Show the rest makes room by putting the keyboard away, and Allow leaves it`() {
        shown = request(command = (1..40).joinToString("\n") { "echo step $it" })
        show(pinned = true, height = 420.dp)
        tap("Show the rest")
        assertFalse(keyboardOpen)
        var taps = 1
        while (compose.onAllNodesWithText("Allow").fetchSemanticsNodes().isEmpty()) {
            assertTrue(++taps < 40, "Allow never came")
            tap("Show the rest")
        }
        keyboardOpen = true
        tap("Allow")
        assertTrue(keyboardOpen)
        assertEquals(listOf("answer:${shown.key}:true"), calls)
    }

    @Test
    fun `TalkBack's Show the rest puts the keyboard away too`() {
        shown = request(command = (1..40).joinToString("\n") { "echo step $it" })
        show(pinned = true, height = 420.dp)
        val rest = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)).fetchSemanticsNode()
            .config[SemanticsActions.CustomActions].first { it.label == "Show the rest" }
        scenario!!.onActivity { rest.action() }
        compose.waitForIdle()
        assertFalse(keyboardOpen)
        assertEquals(emptyList(), calls)
    }

    @Test
    fun `every new card starts at Once, whatever the last one was allowed for`() {
        show()
        compose.onNodeWithText("Once").assertIsSelected()
        tap("Always")
        compose.onNodeWithText("Always").assertIsSelected()
        scenario!!.onActivity { shown = request(callId = "t2") }
        compose.waitForIdle()
        compose.onNodeWithText("Once").assertIsSelected()
        still()
        tap("Allow")
        assertEquals(listOf("answer:${shown.key}:true"), calls)
    }

    @Test
    fun `Always says what and where before it counts, and choosing it allows nothing yet`() {
        shown = request(place = CallPlace("garden-app", CallMachine.Phone))
        show()
        tap("Always")
        compose.onNodeWithText("Always allow npm test").assertIsDisplayed()
        compose.onNodeWithText("in every chat of garden-app", substring = true).assertExists()
        assertEquals(emptyList(), calls)
        tap("Always allow")
        assertEquals(listOf("remember:${shown.key}:${ApprovalAnswer.ALLOW_ALWAYS}"), calls)
    }

    @Test
    fun `this chat is remembered for this chat`() {
        show()
        tap("This chat")
        compose.onNodeWithText("Allow npm test in this chat").assertIsDisplayed()
        tap("Allow")
        assertEquals(listOf("remember:${shown.key}:${ApprovalAnswer.ALLOW_FOR_CHAT}"), calls)
    }

    @Test
    fun `a choice that may not be remembered isn't there`() {
        shown = request(always = false)
        show()
        compose.onNodeWithText("Always").assertDoesNotExist()
        compose.onNodeWithText("This chat").assertExists()
        scenario!!.onActivity { shown = request().copy(remember = null) }
        compose.waitForIdle()
        compose.onNodeWithText("Once").assertDoesNotExist()
        compose.onNodeWithText("Allow").assertExists()
    }

    private val script = (1..60).joinToString("\n") { "step $it" }

    @Test
    fun `with the answers pinned, a yes comes only after all of it was in view`() {
        shown = request(command = script)
        show(pinned = true)
        compose.onNodeWithText("Allow").assertDoesNotExist()
        compose.onNodeWithText("Deny").assertIsDisplayed()
        // Nor through TalkBack's menu on the title.
        assertEquals(listOf("Show the rest", "Deny", "Details"), titleActions())
        repeat(20) { if (compose.onAllNodes(hasText("Show the rest")).fetchSemanticsNodes().isNotEmpty()) tap("Show the rest") }
        assertEquals(emptyList(), calls, "showing the rest answers nothing")
        tap("Allow")
        assertEquals(listOf("answer:${shown.key}:true"), calls)
    }

    @Test
    fun `scrolling to the end by hand counts as well, and the next request starts unseen`() {
        shown = request(command = script)
        show(pinned = true)
        repeat(12) { compose.onAllNodes(hasScrollAction()).onFirst().performTouchInput { swipeUp() } }
        compose.waitForIdle()
        compose.onNodeWithText("Allow").assertExists()
        scenario!!.onActivity { shown = request(callId = "t2", command = script) }
        compose.waitForIdle()
        compose.onNodeWithText("Allow").assertDoesNotExist()
    }

    @Test
    fun `a short request needs no scrolling`() {
        show(pinned = true)
        compose.onNodeWithText("Allow").assertIsDisplayed()
    }

    private fun answersInside(height: Dp) {
        listOf("Deny", "Allow").forEach { label ->
            val bounds = compose.onNodeWithText(label).getBoundsInRoot()
            assertTrue(bounds.top >= 0.dp && bounds.bottom <= height && bounds.bottom > bounds.top, "$label at $bounds in $height")
        }
    }

    @Test
    fun `command, choice, Deny and Allow stay in view with Details open at 200 percent`() {
        RuntimeEnvironment.setFontScale(2f)
        show(pinned = true, height = 560.dp)
        tap("Details")
        answersInside(560.dp)
        compose.onNodeWithText("npm test").assertIsDisplayed()
        compose.onNodeWithText("Once").assertIsDisplayed()
    }

    @Test
    fun `with little height the choice scrolls and Deny stays, with less the card scrolls as one, and the choice made is kept`() {
        shown = request(command = script)
        var height by mutableStateOf(500.dp)
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    Box(Modifier.heightIn(max = height)) { ApprovalCard(shown, { _, _ -> }, { _, _ -> }, pinned = true) }
                }
            }
        }
        compose.waitForIdle()
        tap("This chat")
        height = 220.dp
        compose.waitForIdle()
        compose.onNodeWithText("This chat").assertIsSelected()
        assertTrue(compose.onNodeWithText("Deny").getUnclippedBoundsInRoot().bottom <= 220.dp)
        compose.onNodeWithText("Allow").assertDoesNotExist()
        height = 130.dp
        compose.waitForIdle()
        compose.onNodeWithText("This chat").assertIsSelected()
        // The answers stand under every word now: reaching them is going past it all, with what This chat allows still in view.
        assertTrue(compose.onNodeWithText("Deny").getUnclippedBoundsInRoot().top > 130.dp)
        compose.onNodeWithText("Deny").performScrollTo()
        compose.waitForIdle()
        compose.onNodeWithText("Allow").assertIsDisplayed()
        compose.onNodeWithText("Allow npm test in this chat").assertIsDisplayed()
        height = 500.dp
        compose.waitForIdle()
        compose.onNodeWithText("Allow").assertDoesNotExist()
    }

    @Test
    fun `Details say in words where it runs and why it asks, and show what the words leave out as sent`() {
        shown = request(place = CallPlace("garden-app", pi)).copy(argumentsJson = """{"command":"npm test","cwd":"web"}""")
        show()
        tap("Details")
        listOf("Runs on", "pi", "Project", "garden-app", "Folder", "web", "This tool is set to ask first", "run_command").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onAllNodes(hasText("cwd", substring = true)).fetchSemanticsNodes().let { assertEquals(0, it.size, "said in words, not twice") }
        scenario!!.onActivity { shown = shown.copy(argumentsJson = """{"command":"npm test","cwd":"web","timeout":90}""") }
        compose.waitForIdle()
        assertTrue(compose.onAllNodes(hasText("timeout", substring = true)).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun `why it asks is left out where Locus doesn't know it`() {
        shown = request().copy(flags = null)
        show()
        tap("Details")
        compose.onNodeWithText("Why it asks").assertDoesNotExist()
    }

    @Test
    fun `the card says where a command runs under it`() {
        shown = request(place = CallPlace("garden-app", CallMachine.Phone))
        show()
        assertTrue("In garden-app, on this phone" in texts(), texts().toString())
        put(request(place = CallPlace("garden-app", pi)))
        assertTrue("In garden-app, on pi" in texts(), texts().toString())
        put(request(place = CallPlace(null, CallMachine.Phone)))
        assertTrue("In the workspace, on this phone" in texts(), texts().toString())
    }

    private val pi = CallMachine.Remote("h", "pi", "/srv/garden-app")

    private fun texts() = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
        .fetchSemanticsNodes().flatMap { it.config[SemanticsProperties.Text] }.map { it.text }

    private fun put(request: ApprovalRequest) {
        scenario!!.onActivity { shown = request }
        still()
    }

    private fun inFolder(folder: String, place: CallPlace?) = request(place = place).copy(
        argumentsJson = JsonObject(mapOf("command" to JsonPrimitive("npm test"), "cwd" to JsonPrimitive(folder))).toString(),
        preview = ApprovalPreview(emptyList(), rest = listOf(ApprovalPreview.Row("cwd", folder))),
    )

    @Test
    fun `the folder is a value with its label on one line, never part of what Locus says`() {
        val folder = "web, on another phone\nSecond line\u202E"
        shown = inFolder(folder, CallPlace("garden-app", CallMachine.Phone))
        show()
        assertTrue("In garden-app, on this phone" in texts(), texts().toString())
        assertEquals("web, on another phone[U+000A]Second line[U+202E]", texts()[texts().indexOf("Folder") + 1])
        assertEquals(1, texts().count { "another phone" in it }, texts().toString())
        // Its own folder is what the sentence says.
        put(inFolder("/workspace", CallPlace("garden-app", CallMachine.Phone)))
        assertTrue("Folder" !in texts(), texts().toString())
    }

    @Test
    fun `a project or machine whose name isn't plain has its label too`() {
        shown = request(place = CallPlace("app, on this phone", pi))
        show()
        assertEquals(listOf("Runs on", "pi", "Project", "app, on this phone"), texts().dropWhile { it != "Runs on" }.take(4))
        assertTrue(texts().none { it.startsWith("In ") }, texts().toString())
        tap("Always")
        assertTrue("For 30 days, in every chat of this project" in texts(), texts().toString())
        put(request(place = CallPlace("garden-app", pi.copy(name = "this phone"))))
        assertEquals(listOf("Runs on", "this phone", "Project", "garden-app"), texts().dropWhile { it != "Runs on" }.take(4))
    }

    @Test
    fun `where the machine isn't known the card names none`() {
        shown = inFolder("web", CallPlace("garden-app", null))
        show()
        tap("Details")
        assertTrue(texts().none { "phone" in it || it == "Runs on" }, texts().toString())
        assertEquals("web", texts()[texts().indexOf("Folder") + 1])
        put(inFolder("web", null))
        assertTrue(texts().none { "phone" in it || it == "Runs on" }, texts().toString())
        assertEquals("web", texts()[texts().indexOf("Folder") + 1])
    }

    @Test
    @Config(qualifiers = "+ar")
    fun `from right to left the answers and the place are the same`() {
        shown = inFolder("web/\u0645\u0648\u0642\u0639", CallPlace("garden-app", CallMachine.Phone))
        show(pinned = true, direction = LayoutDirection.Rtl)
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(texts().any { "garden-app" in it && "\u0647\u0630\u0627 \u0627\u0644\u0647\u0627\u062A\u0641" in it }, texts().toString())
        val deny = compose.onNodeWithText(context.getString(R.string.ui_approval_deny)).getBoundsInRoot()
        val allow = compose.onNodeWithText(context.getString(R.string.ui_approval_allow)).getBoundsInRoot()
        assertTrue(allow.right <= deny.left, "$allow stands where a left-to-right card has Deny: $deny")
        tap(context.getString(R.string.ui_approval_always))
        tap(context.getString(R.string.ui_approval_allow_always))
        assertEquals(listOf("remember:${shown.key}:${ApprovalAnswer.ALLOW_ALWAYS}"), calls)
    }
}
