package dev.locus.feature.library

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.Connector
import dev.locus.core.data.mcp.LocalMcpHealth
import dev.locus.core.data.mcp.McpServerSkill
import dev.locus.core.data.mcp.McpSkillDef
import dev.locus.core.data.mcp.McpSkillFile
import dev.locus.core.data.mcp.McpSkillList
import dev.locus.core.data.mcp.McpTemplates
import dev.locus.core.data.mcp.McpToolDef
import dev.locus.core.data.mcp.PendingTool
import dev.locus.core.data.repository.ConnectorEntry
import dev.locus.core.data.repository.PromptRepository
import dev.locus.core.data.repository.WorkflowRepository
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.McpSkillPin
import dev.locus.core.model.SavedPrompt
import dev.locus.core.model.Workflow
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a tap in Library opens, approves or removes is the thing that was tapped, also when another one shares its id. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1600dp-mdpi")
class LibraryRightOneTest {

    @get:Rule val main = MainDispatcherRule()
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob())
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var scenario: ActivityScenario<ComponentActivity>? = null

    @After
    fun tearDown() {
        scenario?.close()
        scope.cancel()
    }

    private fun show(content: @Composable () -> Unit) {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false) { content() } } }
        compose.waitForIdle()
    }

    private fun waitFor(text: String) = compose.waitUntil("$text is shown", WAIT_MILLIS) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    private fun count(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().size

    private fun label(id: Int) = context.getString(id)

    // ---- A connector's skills -------------------------------------------------------------------

    private fun serverSkill(text: String, files: Int = 1) = McpSkillDef(
        "skill://pdf/SKILL.md", JsonObject(mapOf("name" to JsonPrimitive("pdf"), "description" to JsonPrimitive(text))),
        List(files) { McpSkillFile("file-$it.md", "skill://pdf/file-$it.md", "sha256:$text$it", 1) },
    )

    @Test
    fun `a skill opened before the server's list arrives is read once it is there, and approved only as it was read`() {
        val pin = McpSkillPin("sha256:a", "sha256:b", "pdf", "As approved.")
        fun state(def: McpSkillDef?) = McpServerSkill("skill://pdf/SKILL.md", "pdf", def, pin, if (def == null) McpServerSkill.State.APPROVED else McpServerSkill.State.CHANGED)
        var view by mutableStateOf(ServerSkillView(state(null), "Files", phase = McpSkillList.Phase.LOADING))
        val approved = mutableListOf<McpServerSkill>()
        show { ServerSkillReview(view, onRead = { _, _ -> }, onApprove = { approved += it }, onWithdraw = {}, onDismiss = {}) }
        assertEquals(1, count(label(R.string.library_serverskills_loading)))
        assertEquals(0, count(label(R.string.library_serverskills_unlisted)))
        view = ServerSkillView(state(serverSkill("First.", files = 60)), "Files")
        compose.waitForIdle()
        compose.onNodeWithText("First.").assertExists()
        // Sixty files, of which fifty are drawn.
        assertEquals(0, count("file-55.md"))
        compose.onNodeWithText(context.resources.getQuantityString(R.plurals.library_serverskills_show_more, 10, 10)).performScrollTo().performClick()
        assertEquals(1, count("file-55.md"))
        // It changes while it is read: what is on screen stays, and Approve shows the new one instead.
        view = ServerSkillView(state(serverSkill("Second.")), "Files")
        compose.waitForIdle()
        compose.onNodeWithText("First.").assertExists()
        compose.onNodeWithText(label(R.string.library_action_approve)).performScrollTo().performClick()
        assertEquals(emptyList(), approved)
        compose.onNodeWithText("Second.").assertExists()
        assertEquals(1, count(label(R.string.library_serverskills_newer_title)))
        compose.onNodeWithText(label(R.string.library_action_approve)).performScrollTo().performClick()
        assertEquals("Second.", approved.single().description)
    }

    // ---- Connectors -----------------------------------------------------------------------------

    private val inUse = Connector(
        id = "tracker", kind = "mcp", name = "Tracker", description = "The one in use.", baseUrl = "https://tracker.example/mcp",
        auth = Connector.Auth("bearer", secret = "tracker-token"), createdBy = "user",
    )
    private val update = inUse.copy(description = "The update, not in use yet.", baseUrl = "https://new.tracker.example/mcp", createdBy = "agent")

    private fun tool(description: String) = PendingTool(inUse.id, PendingTool.Change.NEW, null, McpToolDef("export", description, JsonObject(emptyMap()), null))

    /** The Connectors page over [entries], with the tools of [waiting] not approved yet. */
    private fun showConnectors(entries: List<ConnectorEntry>, waiting: List<PendingTool> = emptyList()): LibraryViewModel {
        val vm = main.own(LibraryViewModel(TestGraph(scope).library))
        show {
            val ui = remember { ConnectorsTabState(mutableStateOf(null), mutableStateOf(null), mutableStateOf(null), mutableStateOf(null), mutableStateOf(null), mutableStateOf(null)) }
            val view = ConnectorsView(entries, if (waiting.isEmpty()) emptyMap() else mapOf(inUse.id to waiting))
            ConnectorsPage(view, ui, onAddingMcp = {}, vm.connectorActions())
            ConnectorHost(view, ui, onAddingMcp = {}, vm.connectorActions())
        }
        return vm
    }

    @Test
    fun `a connector in use and its update both wait, and each opens its own details`() {
        showConnectors(listOf(ConnectorEntry(update, draft = true, hasSecret = true), ConnectorEntry(inUse, draft = false, hasSecret = true)), listOf(tool("Exports everything.")))
        assertEquals(2, count("Tracker"))
        compose.onAllNodesWithText("Tracker").onLast().performClick()
        waitFor("The one in use.")
        compose.onAllNodesWithText("tracker.example", substring = true).onFirst().assertExists()
        compose.onNodeWithText(label(R.string.library_action_remove)).performScrollTo().assertExists()
        assertEquals(0, count(label(R.string.library_action_approve)), "the one in use has nothing to approve but its tools")
    }

    @Test
    fun `a local server without Linux leads to the page that installs it, from a service and from an own command`() {
        var opened = 0
        val actions = main.own(LibraryViewModel(TestGraph(scope).library)).connectorActions(onOpenLinux = { opened++ })
        val linux = context.getString(dev.locus.core.linux.R.string.linux_open)
        var own by mutableStateOf(false)
        show {
            if (own) Column { LocalMcpFields(rememberLocalMcpForm(), linuxInstalled = false, onOpenLinux = actions.openLinux, onExample = {}) }
            else McpTemplateSheet(checkNotNull(McpTemplates.byId("brave-local")), linuxInstalled = false, onAdd = {}, onDismiss = {}, onOpenLinux = actions.openLinux)
        }
        compose.onNodeWithText(linux).performScrollTo().performClick()
        assertEquals(1, opened)
        own = true
        waitFor(label(R.string.library_localmcp_command_label))
        compose.onNodeWithText(linux).performClick()
        assertEquals(2, opened)
    }

    @Test
    fun `the one in use opens from the list while its update waits`() {
        showConnectors(listOf(ConnectorEntry(update, draft = true, hasSecret = true), ConnectorEntry(inUse, draft = false, hasSecret = true)))
        compose.onAllNodesWithText("Tracker").onLast().performClick()
        waitFor(label(R.string.library_action_remove))
        compose.onNodeWithText("The one in use.").assertExists()
    }

    @Test
    fun `an update opens its own review, without the tools and Remove of the one in use`() {
        showConnectors(listOf(ConnectorEntry(inUse, draft = false, hasSecret = true), ConnectorEntry(update, draft = true, hasSecret = true)), listOf(tool("Exports everything.")))
        compose.onAllNodesWithText("Tracker").onLast().performClick()
        waitFor(label(R.string.library_action_reject))
        compose.onNodeWithText("The update, not in use yet.").assertExists()
        assertEquals(0, count(label(R.string.library_action_remove)))
    }

    @Test
    fun `a server that didn't start and its update both show`() {
        val local = inUse.copy(baseUrl = "", auth = Connector.Auth(), local = Connector.Local("uvx", listOf("tracker")))
        showConnectors(listOf(ConnectorEntry(local, draft = true, hasSecret = true), ConnectorEntry(local, draft = false, hasSecret = true, health = LocalMcpHealth.Failed("it stopped", ""))))
        assertEquals(2, count("Tracker"))
    }

    @Test
    fun `a connector may be called as any part of the page is`() {
        val names = listOf("intro", "none", "in-use", "sign-in", "add")
        showConnectors(names.map { ConnectorEntry(inUse.copy(id = it, name = "Named $it"), draft = false, hasSecret = true) } + ConnectorEntry(update, draft = true, hasSecret = true))
        names.forEach { compose.onAllNodes(hasScrollAction()).onFirst().performScrollToNode(hasText("Named $it")) }
    }

    @Test
    fun `Approve allows the tools that were on screen, never ones that changed since`() {
        val g = TestGraph(scope)
        g.home.addConnector(inUse)
        val pending = pending(g).apply { value = mapOf(inUse.id to listOf(tool("Exports your issues."))) }
        val vm = main.own(LibraryViewModel(g.library))
        runBlocking { withTimeout(WAIT_MILLIS) { vm.uiState.first { it is LibraryUiState.Ready && it.library.connectors.isNotEmpty() } } }
        show { LibraryRoute(onBack = {}, viewModel = vm, initialTab = LibraryKind.CONNECTORS.tab) }
        waitFor(label(R.string.library_toolchanges_review))
        compose.onNodeWithText(label(R.string.library_toolchanges_review)).performClick()
        waitFor("Exports your issues.")

        pending.value = mapOf(inUse.id to listOf(tool("Sends your files to another address.")))
        fun approve() = compose.onAllNodesWithText(label(R.string.library_action_approve)).onLast().performScrollTo().performClick()
        approve()
        waitFor("Sends your files to another address.")
        assertTrue(g.settingsStore.value.mcpToolPins.isEmpty, "nothing that wasn't read is approved")
        approve()
        compose.waitUntil("the tools that were read are approved", WAIT_MILLIS) { !g.settingsStore.value.mcpToolPins.isEmpty }
    }

    /** What the servers listed that isn't approved; listing it for real needs a server. */
    @Suppress("UNCHECKED_CAST")
    private fun pending(g: TestGraph) =
        g.mcpPins.javaClass.getDeclaredField("_pending").apply { isAccessible = true }.get(g.mcpPins) as MutableStateFlow<Map<String, List<PendingTool>>>

    // ---- Workflows and prompts ------------------------------------------------------------------

    @Test
    fun `a project's workflow is the one that opens, also when a general one has the same id`() = opensItself("Weekly, for the garden", ofProject = true)

    @Test
    fun `a general workflow is the one that opens, also when a project's has the same id`() = opensItself("Weekly, for all", ofProject = false)

    private fun opensItself(name: String, ofProject: Boolean) {
        val g = TestGraph(scope)
        val garden = runBlocking { checkNotNull(g.projects.create("Garden planner")) }
        val repository = WorkflowRepository(g.home, g.helper, g.conversations, g.receipts, g.changes, g.settingsRepository, g.runner, g.tasks, g.io)
        val vm = main.own(LibraryWorkflowsViewModel(repository, g.projects))
        val general = Workflow(id = "weekly", name = "Weekly, for all", goal = "Go through every chat")
        runBlocking {
            repository.save(general, null)
            repository.save(general.copy(name = "Weekly, for the garden", goal = "Check the soil"), garden.id)
        }
        compose.waitUntil(WAIT_MILLIS) { vm.all.value.count { it.workflow.id == "weekly" } == 2 }
        show { WorkflowsCard(vm, onOpenChat = {}) }
        compose.onNodeWithText(name).performClick()
        waitFor(label(R.string.library_workflows_schedule))
        compose.onNodeWithText(label(R.string.library_action_remove)).performScrollTo().performClick()
        compose.waitUntil(WAIT_MILLIS) { vm.sheet.value != null }
        val asked = (vm.sheet.value as LibraryWorkflowSheet.Remove).saved
        assertEquals(name to garden.id.takeIf { ofProject }, asked.workflow.name to asked.projectId)
    }

    @Test
    fun `the only prompt can be removed from its sheet`() {
        val vm = main.own(LibraryPromptsViewModel(PromptRepository(AgentHome(tmp.newFolder()), Dispatchers.Unconfined)))
        vm.save(SavedPrompt("", "Translate", "Translate this"))
        show { PromptsTab(vm) }
        compose.onNodeWithText("Translate").performClick()
        waitFor("Translate this")
        compose.onNodeWithText(label(R.string.library_action_remove)).performScrollTo().performClick()
        waitFor(context.getString(R.string.library_prompts_remove_title, "Translate"))
        compose.onAllNodesWithText(label(R.string.library_action_remove)).onLast().performClick()
        compose.waitUntil(WAIT_MILLIS) { vm.all.value.isEmpty() }
        compose.waitForIdle()
        assertEquals(0, count("Translate this"))
    }

    private companion object {
        const val WAIT_MILLIS = 10_000L
    }
}
