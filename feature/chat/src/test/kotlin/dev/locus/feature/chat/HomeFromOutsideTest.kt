package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.repository.WorkspaceEntry
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.Conversation
import dev.locus.core.model.SetupItem
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Home as the release checks see it (docs/TESTING.md, "The release build's screens" and "Update test"): they drive the app on an
 * emulator by the labels on screen, at 720 x 1520 pixels and 280 dpi, and only ever scroll down. This finds the same labels in
 * the same way, so a change to Home that would stop them fails here first. tools/test_app_driver.py keeps the lists the same.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h868dp-280dpi")
class HomeFromOutsideTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val opened = mutableListOf<String>()

    /** What release_screens_test.py taps from Home, in its order, and what that opens. */
    private val tour = listOf(
        "^Library(,|$)" to "library",
        "^Tasks, none yet$" to "tasks",
        "^Workspace, files and Linux$" to "workspace",
        "^Activity, everything it did$" to "activity",
        "^Insights: " to "insights",
        "^Coding agents$" to "agents",
        "^New project$" to "new project",
        "^Reply in the release build$" to "chat c1",
        "^All chats$" to "all chats",
        "^Settings$" to "settings",
    )

    /** What update_test.py taps on Home without scrolling, in the version it updated to. */
    private val updated = listOf(
        "^Library(,|$)" to "library",
        "^Workspace, files and Linux$" to "workspace",
        "^Settings$" to "settings",
        "^Tasks, 1 scheduled$" to "tasks",
    )

    private val actions = HomeActions(
        onStart = {}, onNewChat = {}, onOpenConversation = { opened += "chat $it" }, onOpenMessage = { _, _ -> }, onDelete = {}, onPin = { _, _ -> }, onRename = { _, _ -> }, onSearch = {},
        onOpenSettings = { opened += "settings" }, onOpenLibrary = { opened += "library" }, onOpenTasks = { opened += "tasks" }, onOpenWorkspace = { opened += "workspace" },
        onOpenActivity = { opened += "activity" }, onOpenAnalytics = { opened += "insights" }, onOpenAgents = { opened += "agents" },
        onOpenProjects = { opened += "projects" }, onNewProject = { opened += "new project" },
    )

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    /** After Quick start with a model: every setup step is still offered. */
    private fun show(counts: HomeCounts, vararg titles: String) {
        val now = System.currentTimeMillis()
        val rows = titles.mapIndexed { i, title ->
            ConversationRow(Conversation("c${i + 1}", title, "a", "", now - 60_000, now - 60_000L * i), running = false, needsApproval = false, providerName = "Custom")
        }
        val state = ConversationsUiState.Ready(rows = rows, hasProvider = true, setup = SetupItem.entries, counts = counts)
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { ConversationsScreen(state, actions, composer = HomeComposer(Fx.settings)) } }
        }
        settle()
    }

    private fun settle() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(1_500)
        compose.waitForIdle()
    }

    private fun nodes(matcher: SemanticsMatcher): List<SemanticsNode> = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes()

    /** Where the first text or description that matches is on screen; what the message box covers isn't. */
    private fun find(pattern: String): Rect? {
        val box = nodes(hasSetTextAction()).last().boundsInRoot
        val all = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) or SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription)
        return nodes(all).firstOrNull { node ->
            val said = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            val at = node.boundsInRoot
            !at.isEmpty && at.top < box.top && said.any { Regex(pattern).containsMatchIn(it) }
        }?.boundsInRoot
    }

    private fun tap(pattern: String, scroll: Boolean) {
        repeat(if (scroll) 12 else 1) {
            find(pattern)?.let { at ->
                compose.onAllNodes(isRoot()).onFirst().performTouchInput { down(at.center); up() }
                settle()
                return
            }
            if (scroll) {
                compose.onAllNodes(isRoot()).onFirst().performTouchInput { swipe(Offset(width / 2f, height * 0.7f), Offset(width / 2f, height * 0.4f), 400) }
                settle()
            }
        }
        fail("Not on screen: $pattern")
    }

    @Test
    fun `the release check finds every door in its order, and Home again after each`() {
        show(HomeCounts(), "Reply in the release build")
        for ((label, opens) in tour) {
            opened.clear()
            tap(label, scroll = true)
            if (opens == "all chats") {
                assertNotNull(find("^1 chat$") ?: textAnywhere("^1 chat$"), "All chats doesn't say how many")
                scenario!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                settle()
            } else {
                assertEquals(listOf(opens), opened, label)
            }
            assertNotNull(find("^Insights: "), "$label: back on Home, its door to Insights is out of sight")
        }
    }

    private fun textAnywhere(pattern: String): Unit? =
        Unit.takeIf { nodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)).any { n -> n.config[SemanticsProperties.Text].any { Regex(pattern).containsMatchIn(it.text) } } }

    @Test
    fun `the update check finds its doors without scrolling, and the chat by its title`() {
        val file = WorkspaceEntry("tide-table.txt", "tide-table.txt", false, 20, System.currentTimeMillis())
        show(HomeCounts(memories = 1, tasksActive = 1, tasksTotal = 1, recentFiles = listOf(file)), "Saved both of them", "Reply from before the update")
        for ((label, opens) in updated) {
            opened.clear()
            tap(label, scroll = false)
            assertEquals(listOf(opens), opened, label)
        }
        opened.clear()
        tap("^Reply from before the update$", scroll = true)
        assertTrue("chat c2" in opened, opened.toString())
    }
}
