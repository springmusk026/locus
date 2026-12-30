package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.ApprovalAnswer
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.ApprovalScope
import dev.locus.core.agent.CallMachine
import dev.locus.core.agent.CallPlace
import dev.locus.core.agent.RememberOffer
import dev.locus.core.data.needsyou.NeedsYouFeed
import dev.locus.core.data.needsyou.Waiting
import dev.locus.core.designsystem.ListDetailPanes
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.Conversation
import dev.locus.core.model.ToolRisk
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Home's requests: the oldest first, each in its place while the user looks, and each answered only for itself (docs/design/needs-you.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h2400dp-mdpi")
class HomeAsksTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val now = 1_800_000_000_000L
    private val calls = mutableListOf<String>()
    private var feed by mutableStateOf(NeedsYouFeed())
    private var rows by mutableStateOf((1..5).map(::row))
    private var tools: Map<String, String> = emptyMap()

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun row(i: Int) =
        ConversationRow(Conversation("c$i", "Chat number $i", "a", "", now - 3_600_000, now - 60_000L * i), running = false, needsApproval = false, providerName = "Anthropic")

    private fun request(id: String) = ApprovalRequest(
        "c$id", id, "run_command", ToolRisk.EXECUTE, "Run: step $id", """{"command":"step $id"}""",
        remember = RememberOffer(ApprovalScope("run_command", ApprovalScopeKind.COMMAND, "step $id", "step $id"), always = true),
        flags = emptySet(), place = CallPlace("garden-app", CallMachine.Phone),
    )

    private fun ask(id: Int) = Waiting.Approval(request("$id"), "Chat number $id", redacted = false, since = id.toLong())

    private fun answer(key: String, answer: ApprovalAnswer) {
        calls += "${key.substringAfter('/')}:$answer"
        feed = NeedsYouFeed(waiting = feed.waiting.filter { (it as Waiting.Approval).request.key != key })
    }

    private val actions = HomeActions(
        onStart = {}, onNewChat = {}, onOpenConversation = {}, onOpenMessage = { _, _ -> }, onDelete = {}, onPin = { _, _ -> }, onRename = { _, _ -> },
        onOpenSettings = {}, onOpenLibrary = {}, onOpenTasks = {}, onOpenWorkspace = {}, onOpenActivity = {}, onOpenAnalytics = {}, onSearch = {},
    )

    @Composable
    private fun Home() = ConversationsScreen(
        ConversationsUiState.Ready(rows = rows, hasProvider = true), actions, now = now, needsYou = feed, needsYouActions = NeedsYouActions(onAnswer = ::answer), activeTool = { tools[it] },
    )

    private fun show(content: @Composable () -> Unit = { Home() }) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false) { content() } } }
        still()
    }

    private fun pass(ms: Long) {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    private fun still() = pass(1500)

    private fun top(text: String) = compose.onAllNodesWithText(text).onFirst().getUnclippedBoundsInRoot().top

    private fun centre(text: String): Offset {
        val b = compose.onAllNodesWithText(text).onFirst().getUnclippedBoundsInRoot()
        return Offset((b.left + b.right).value / 2, (b.top + b.bottom).value / 2)
    }

    private fun tap(at: Offset) {
        compose.onAllNodes(isRoot()).onFirst().performTouchInput { down(at); up() }
        compose.waitForIdle()
    }

    @Test
    fun `a request that comes in while Home is open goes under the ones there, and none of them moves`() {
        feed = NeedsYouFeed(waiting = listOf(ask(1)))
        show()
        val one = top("step 1")
        for (next in 2..3) {
            feed = NeedsYouFeed(waiting = feed.waiting + ask(next))
            still()
            assertEquals(one, top("step 1"))
            assertTrue(top("step $next") > top("step ${next - 1}"))
        }
        // One that waits for longer but was told of later doesn't come in above them either.
        feed = NeedsYouFeed(waiting = listOf(ask(0)) + feed.waiting)
        still()
        assertEquals(one, top("step 1"))
        assertTrue(top("step 0") > top("step 3"))
    }

    @Test
    fun `an answer counts once, for the card it was given on`() {
        feed = NeedsYouFeed(waiting = listOf(ask(1), ask(2), ask(3)))
        show()
        val allow = centre("Allow")
        tap(allow)
        pass(150)
        tap(allow)
        assertEquals(listOf("1:ALLOW"), calls)
        still()
        tap(centre("Allow"))
        assertEquals(listOf("1:ALLOW", "2:ALLOW"), calls)
    }

    @Test
    fun `a locked chat at work says that it works, not with what`() {
        rows = listOf(row(1).copy(running = true, locked = true, redacted = true), row(2).copy(running = true))
        tools = mapOf("c1" to "web_search", "c2" to "web_search")
        show()
        val texts = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes().flatMap { it.config[SemanticsProperties.Text] }.map { it.text }
        assertEquals(1, texts.count { "earch" in it && "web" in it.lowercase() }, texts.toString())
        assertTrue("Working" in texts, texts.toString())
    }

    @Test
    @Config(qualifiers = "w1000dp-h800dp-mdpi")
    fun `beside its chat, one answer settles both, and the next request in either place starts its own wait`() {
        feed = NeedsYouFeed(waiting = listOf(ask(1), ask(2)))
        show {
            ListDetailPanes(
                list = { Home() },
                detail = {
                    ChatDockFrame(null, {}, waiting = true, cards = {}, composer = {}, request = {
                        DockApprovalCard((feed.waiting.firstOrNull() as? Waiting.Approval)?.request, null, { key, yes -> answer(key, if (yes) ApprovalAnswer.ALLOW else ApprovalAnswer.DENY) }, ::answer, null, {})
                    })
                },
            )
        }
        val home = centre("Allow")
        val dock = compose.onAllNodesWithText("Allow").onLast().getUnclippedBoundsInRoot().let { Offset((it.left + it.right).value / 2, (it.top + it.bottom).value / 2) }
        assertTrue(dock.x > home.x)
        // By the clock from here on: what moves on screen takes its own time.
        compose.mainClock.autoAdvance = false
        tap(dock)
        pass(150)
        assertEquals(1, compose.onAllNodesWithText("Always").fetchSemanticsNodes().size - 1, "both show the next one")
        tap(home)
        tap(dock)
        assertEquals(listOf("1:ALLOW"), calls)
        compose.mainClock.autoAdvance = true
        still()
        tap(centre("Allow"))
        assertEquals(listOf("1:ALLOW", "2:ALLOW"), calls)
        assertEquals(0, compose.onAllNodesWithText("Allow").fetchSemanticsNodes().size)
    }

    @Test
    fun `after the app was closed by the system the card asks from the start`() {
        feed = NeedsYouFeed(waiting = listOf(ask(1)))
        var registry = SaveableStateRegistry(emptyMap()) { true }
        var shown by mutableStateOf(true)
        show { if (shown) CompositionLocalProvider(LocalSaveableStateRegistry provides registry) { Home() } }
        compose.onNodeWithText("Always").performClick()
        compose.onNodeWithText("Details").performClick()
        still()
        compose.onNodeWithText("Always allow").assertExists()
        val saved = registry.performSave()
        shown = false
        compose.waitForIdle()
        registry = SaveableStateRegistry(saved) { true }
        shown = true
        compose.waitForIdle()
        compose.onNodeWithText("Once").assertIsSelected()
        compose.onNodeWithText("Always allow").assertDoesNotExist()
        compose.onNodeWithText("Allow").performClick()
        assertEquals(emptyList(), calls, "it has just come in")
        still()
        compose.onNodeWithText("Allow").performClick()
        assertEquals(listOf("1:ALLOW"), calls)
    }
}
