package dev.locus.feature.activity

import android.content.ComponentName
import android.content.Context
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.repository.ActivityRepository
import dev.locus.core.database.AuditDao
import dev.locus.core.database.AuditEntity
import dev.locus.core.database.ConversationEntity
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * "All in this chat" is a page over everything (docs/design/design-system.md, "Page motion"): the
 * back gesture peeks at everything as it was, cancelling stays on the chat, letting go widens it once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ActivityPagesTest {

    @get:Rule val compose = createEmptyComposeRule()

    @get:Rule val main = MainDispatcherRule()

    private val scope = CoroutineScope(SupervisorJob())
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val everything = "Search actions and chats"
    private val oneChat = "Search this chat's actions"

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
        scope.cancel()
    }

    /** [gate], when given, holds back every single-chat read until it completes. */
    private fun viewModel(gate: CompletableDeferred<Unit>? = null, chat: String? = null): ActivityViewModel {
        val g = TestGraph(scope)
        runBlocking {
            val now = System.currentTimeMillis()
            g.database.conversationDao.upsert(ConversationEntity("c1", "Invoice parser", "", "", now, now))
            g.database.conversationDao.upsert(ConversationEntity("c2", "Lisbon trip", "", "", now, now))
            listOf("c1", "c2", "c1").forEachIndexed { i, chat ->
                g.database.auditDao.insert(AuditEntity("a$i", chat, "call$i", "read_file", """{"path":"notes.md"}""", ApprovalDecision.AUTO_ALLOWED.name, "ok", false, now - i * 60_000L, now - i * 60_000L + 10))
            }
        }
        val base = g.database.auditDao
        val audit = if (gate == null) {
            base
        } else {
            object : AuditDao by base {
                override fun observeBrowseChat(
                    conversationId: String,
                    since: Long,
                    until: Long,
                    allTools: Boolean,
                    tools: List<String>,
                    allDecisions: Boolean,
                    decisions: List<String>,
                    onlyErrors: Boolean,
                    limit: Int,
                ): Flow<List<AuditEntity>> = flow {
                    gate.await()
                    emitAll(base.observeBrowseChat(conversationId, since, until, allTools, tools, allDecisions, decisions, onlyErrors, limit))
                }
            }
        }
        return main.own(ActivityViewModel(ActivityRepository(audit, g.secrets), g.conversations, g.settingsRepository)).also { it.start(chat) }
    }

    private fun shows(text: String) = compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun back(step: (OnBackPressedDispatcher) -> Unit) {
        scenario!!.onActivity { step(it.onBackPressedDispatcher) }
        compose.waitForIdle()
    }

    private fun event(progress: Float) = BackEventCompat(0f, 0f, progress, BackEventCompat.EDGE_LEFT)

    @Test
    fun `opened from Insights on what failed, the filters say so and can be cleared`() {
        val g = TestGraph(scope)
        val now = System.currentTimeMillis()
        runBlocking {
            g.database.conversationDao.upsert(ConversationEntity("c1", "Invoice parser", "", "", now, now))
            listOf("ok" to false, "broken" to true).forEach { (id, error) ->
                g.database.auditDao.insert(AuditEntity(id, "c1", "call-$id", "read_file", "{}", ApprovalDecision.AUTO_ALLOWED.name, "", error, now, now))
            }
        }
        val vm = main.own(ActivityViewModel(ActivityRepository(g.database.auditDao, g.secrets), g.conversations, g.settingsRepository))
        vm.start(null, failedIn = TimeRange.Week)
        fun calls(until: Int) = runBlocking { vm.uiState.first { s -> !s.loading && s.days.flatMap { it.runs }.sumOf { it.actions } == until } }
        val failed = calls(1)
        assertEquals(ActivityFilters(status = StatusFilter.Failed, range = TimeRange.Week), failed.filters)
        assertEquals("broken", failed.days.single().runs.single().entries.single().id)
        vm.clearFilters()
        assertEquals(ActivityFilters(), calls(2).filters)
    }

    @Test
    fun `back from a chat's view peeks at everything, cancels, then widens once`() {
        val vm = viewModel()
        var left = 0
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { ActivityRoute(onBack = { left++ }, viewModel = vm) } }
        }
        compose.waitUntil(10_000) { !vm.uiState.value.loading && vm.uiState.value.days.isNotEmpty() && shows(everything) }

        scenario!!.onActivity { vm.showChat("c1") }
        compose.waitUntil(10_000) { vm.uiState.value.scopedHere && shows(oneChat) && !shows(everything) }

        back { it.dispatchOnBackStarted(event(0f)) }
        back { it.dispatchOnBackProgressed(event(0.5f)) }
        assertTrue(shows(everything), "the gesture peeks at everything as it was")
        assertTrue(shows(oneChat))
        back { it.dispatchOnBackCancelled() }
        assertTrue(vm.uiState.value.scopedHere, "cancelled: still the chat's view")
        assertTrue(shows(oneChat))
        assertFalse(shows(everything))

        back { it.dispatchOnBackStarted(event(0f)) }
        back { it.dispatchOnBackProgressed(event(0.5f)) }
        back { it.onBackPressed() }
        compose.waitUntil(10_000) { !vm.uiState.value.scopedHere && shows(everything) && !shows(oneChat) }
        assertEquals(0, left, "back widened the view; it didn't leave the screen")
    }

    @Test
    fun `back right after All in this chat widens the view, it doesn't leave the screen`() {
        val vm = viewModel()
        var left = 0
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { ActivityRoute(onBack = { left++ }, viewModel = vm) } }
        }
        compose.waitUntil(10_000) { !vm.uiState.value.loading && shows(everything) }

        // Back at once, without waiting for the chat's entries.
        scenario!!.onActivity { vm.showChat("c1") }
        compose.waitForIdle()
        scenario!!.onActivity { assertTrue(it.onBackPressedDispatcher.hasEnabledCallbacks(), "back is the screen's from the moment the chat's view is asked for") }
        back { it.onBackPressed() }
        assertEquals(0, left)
        assertFalse(vm.backToEverything.value)
        compose.waitUntil(10_000) { !vm.uiState.value.scopedHere && shows(everything) && !shows(oneChat) }
        // Back to everything: back is the app's again (Nav3's predictive pop), not this screen's.
        scenario!!.onActivity { assertFalse(it.onBackPressedDispatcher.hasEnabledCallbacks()) }
    }

    @Test
    fun `back is the screen's as soon as a chat's view is asked for, before its entries arrive`() = runBlocking {
        val entries = CompletableDeferred<Unit>()
        val vm = viewModel(entries)
        val collecting = scope.launch { vm.uiState.collect {} }
        withTimeout(10_000) { vm.uiState.first { !it.loading && it.days.isNotEmpty() } }
        assertFalse(vm.backToEverything.value)
        vm.showChat("c1")
        // The chat's entries are read on another thread; the request is known at once. The test holds c1's entries
        // back until it releases them, so "before they arrive" is deterministic.
        assertTrue(vm.backToEverything.value)
        assertFalse(vm.uiState.value.scopedHere, "the page still shows everything until c1's entries arrive")
        entries.complete(Unit)
        withTimeout(10_000) { vm.uiState.first { it.scopedHere } }
        assertTrue(vm.backToEverything.value)
        vm.showEverything()
        assertFalse(vm.backToEverything.value)
        collecting.cancel()
    }

    @Test
    fun `a chat's view never shows another chat's runs, even while it loads`() = runBlocking {
        val vm = viewModel()
        // One collector records every state and the test waits on what it recorded, so a state the test has
        // seen is always among those it checks. (Waiting on uiState itself could be over before a collector
        // on another thread had recorded anything.)
        val recorded = Channel<ActivityUiState>(Channel.UNLIMITED)
        val collecting = scope.launch { vm.uiState.collect { recorded.send(it) } }
        val seen = mutableListOf<ActivityUiState>()
        suspend fun seeUntil(done: (ActivityUiState) -> Boolean) = withTimeout(10_000) {
            do seen += recorded.receive() while (!done(seen.last()))
        }
        seeUntil { !it.loading && it.days.isNotEmpty() }
        vm.showChat("c1")
        seeUntil { it.scopedHere }
        collecting.cancel()
        val chatViews = seen.filter { it.scopedHere }
        assertTrue(chatViews.isNotEmpty())
        chatViews.forEach { s ->
            assertEquals("c1", s.conversationId)
            assertTrue(s.days.flatMap { it.runs }.all { it.conversationId == "c1" }, "only c1's runs under c1's title")
        }
        assertEquals(ActivityPage("c1"), ActivityPage.of(chatViews.last()))
        assertEquals(ActivityPage.Everything, ActivityPage.of(seen.first { !it.loading }))
    }

    @Test
    fun `a chat's view opened from the chat says its name once, not Activity first`() {
        val gate = CompletableDeferred<Unit>()
        val vm = viewModel(gate, chat = "c1")
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { ActivityRoute(onBack = {}, conversationId = "c1", viewModel = vm) } }
        }
        compose.waitForIdle()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.PaneTitle)).assertDoesNotExist()
        gate.complete(Unit)
        compose.waitUntil(10_000) { !vm.uiState.value.loading }
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Invoice parser")).assertExists()
    }
}
