package dev.locus.feature.chat

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import dev.locus.core.database.ConversationEntity
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.MemoryScope
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Project
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.HiltHostActivity
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Rule
import org.junit.Test
import kotlin.reflect.KClass

/** Projects: the list, one project, and the editor (new and existing), backed by the real view models. */
class ProjectScreenshots : ScreenshotTest() {

    @get:Rule val main = MainDispatcherRule()

    private val scope = CoroutineScope(SupervisorJob())
    private val anthropic = ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5")
    private val router = ProviderConfig("r", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "google/gemini-3-pro")
    private val graph = TestGraph(scope, AppSettings(providers = listOf(anthropic, router), defaultProviderId = "a"))

    @After
    fun tearDown() = scope.cancel()

    /** Relative times count back from the real clock; every one stays under a week, so none turns into a date. */
    private val now = System.currentTimeMillis()
    private val hour = 3_600_000L
    private val day = 24 * hour

    private fun chat(id: String, title: String, project: String?, ago: Long) = runBlocking {
        graph.database.conversationDao.upsert(ConversationEntity(id, title, "a", "", now - ago - hour, now - ago, projectId = project))
        graph.conversations.append(Message("$id-u", id, Role.USER, listOf(Part.Text(title)), now - ago))
    }

    private fun seed(): Triple<Project, Project, Project> = runBlocking {
        val garden = graph.projects.create("garden-app", instructions = "TypeScript, Node 22. Run `npm test` before saying a change works. Never push to main.")!!
        val portfolio = graph.projects.create("Portfolio site", folder = "projects/portfolio", memoryScope = MemoryScope.PROJECT_ONLY)!!
        val taxes = graph.projects.create("Taxes 2026", folder = "projects/taxes-2026")!!
        graph.projects.update(portfolio.copy(providerId = "r", model = "google/gemini-3-pro"))
        // Projects are listed by updatedAt, and a tie leaves the order to chance: a fast run does all of the
        // above in one millisecond. So each gets its own, in the order they were last changed.
        listOf(garden, taxes, portfolio).forEachIndexed { i, p ->
            graph.database.projectDao.upsert(graph.database.projectDao.get(p.id)!!.copy(updatedAt = now - 3 + i))
        }
        chat("c1", "Fix checkout tests", garden.id, 2 * hour)
        chat("c2", "Move the API from Express to Hono", garden.id, 5 * hour)
        chat("c3", "Why is the plants search slow?", garden.id, day + 3 * hour)
        chat("c4", "Bump Stripe to v18", garden.id, 4 * day)
        chat("c5", "Rewrite the About page", portfolio.id, 3 * day)
        Triple(garden, portfolio, taxes)
    }

    private fun projects(): ProjectsViewModel {
        val vm = main.own(ProjectsViewModel(graph.projects, graph.conversations, graph.settingsRepository))
        runBlocking { withTimeout(10_000) { vm.rows.first { it != null } } }
        return vm
    }

    @Test
    fun list() {
        seed()
        val vm = projects()
        runBlocking { withTimeout(10_000) { vm.rows.first { it?.size == 3 } } }
        snap("projects") { ProjectsRoute(onBack = {}, onOpenProject = {}, onNewProject = {}, viewModel = vm) }
    }

    @Test
    fun listEmpty() {
        val vm = projects()
        snap("projects-empty") { ProjectsRoute(onBack = {}, onOpenProject = {}, onNewProject = {}, viewModel = vm) }
    }

    @Test
    fun project() {
        val (garden, _, _) = seed()
        val vm = projects()
        runBlocking { withTimeout(10_000) { vm.chats(garden.id).first { it.size == 4 } } }
        snapAfter("project", emptyList()) { ProjectRoute(garden.id, onBack = {}, onOpenChat = {}, onEdit = {}, viewModel = vm) }
    }

    @Test
    fun projectNoChats() {
        val (_, _, taxes) = seed()
        val vm = projects()
        snapAfter("project-no-chats", emptyList()) { ProjectRoute(taxes.id, onBack = {}, onOpenChat = {}, onEdit = {}, viewModel = vm) }
    }

    @Test
    fun projectMissing() {
        seed()
        val vm = projects()
        snapAfter("project-not-found", emptyList()) { ProjectRoute("deleted-project", onBack = {}, onOpenChat = {}, onEdit = {}, viewModel = vm) }
    }

    // ---- The editor: its route asks Hilt for the view model by key, so the store already holds it.

    private fun editor(id: String?): ViewModelStoreOwner {
        val vm = main.own(ProjectEditorViewModel(id, graph.projects, graph.settingsRepository, graph.tools, graph.library, graph.remote))
        runBlocking { withTimeout(10_000) { vm.state.first { !it.loading && it.tools.isNotEmpty() } } }
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore()
        }
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: KClass<T>, extras: CreationExtras): T = vm as T
        }
        ViewModelProvider.create(owner.viewModelStore, factory)["project-editor-${id ?: "new"}", ProjectEditorViewModel::class]
        return owner
    }

    @Composable
    private fun Editor(owner: ViewModelStoreOwner, id: String?) = CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
        ProjectEditorRoute(id, onBack = {}, onSaved = {}, onDeleted = {})
    }

    @Test
    fun editorNew() {
        val owner = editor(null)
        snapAfter("project-editor-new", emptyList(), heightDp = 1400, activity = HiltHostActivity::class.java) { Editor(owner, null) }
    }

    @Test
    fun editorNewTyped() {
        val owner = editor(null)
        snapAfter("project-editor-new-named", listOf(Step.Type("Home automation")), heightDp = 1400, activity = HiltHostActivity::class.java) { Editor(owner, null) }
    }

    // ---- Rules (docs/design/rules.md).

    private val ruff = dev.locus.core.model.ProjectRule("l", "ruff after edit", dev.locus.core.model.RuleTrigger.AFTER_EDIT, "*.py, scripts/**", "ruff check \$LOCUS_RULE_FILES")
    private val tests = dev.locus.core.model.ProjectRule("t", "Tests pass", dev.locus.core.model.RuleTrigger.BEFORE_FINISH, command = "npm test -- --runInBand", timeoutSeconds = 180)
    private val noPush = dev.locus.core.model.ProjectRule("b", "No push to main", dev.locus.core.model.RuleTrigger.BEFORE_COMMAND, "git push*main", message = "Never push to main; open a pull request instead.")

    /** The rules view model for [project] with [rules] saved, Linux ready unless [linux] is false. */
    private fun rulesVm(project: Project, rules: List<dev.locus.core.model.ProjectRule>, linux: Boolean = true): ProjectRulesViewModel {
        if (linux) graph.linux.runOnHost { command, _ -> ProcessBuilder("sh", "-c", command) }
        runBlocking { graph.settingsRepository.setProjectRules(project.id, rules) }
        val vm = main.own(ProjectRulesViewModel(project.id, graph.projects, graph.linux))
        runBlocking { withTimeout(10_000) { vm.state.first { !it.loading && it.rules.size == rules.size } } }
        return vm
    }

    @Test
    fun rules() {
        val (garden, _, _) = seed()
        val vm = rulesVm(garden, listOf(ruff, tests.copy(enabled = false), noPush))
        snap("project-rules", heightDp = 1200) { ProjectRulesRoute(garden.id, onBack = {}, onOpenLinux = {}, viewModel = vm) }
    }

    @Test
    fun rulesEmpty() {
        val (garden, _, _) = seed()
        val vm = rulesVm(garden, emptyList())
        snap("project-rules-empty") { ProjectRulesRoute(garden.id, onBack = {}, onOpenLinux = {}, viewModel = vm) }
    }

    /** Without Linux, command rules are inactive and the screen says so; block rules still apply. */
    @Test
    fun rulesNoLinux() {
        val (garden, _, _) = seed()
        val vm = rulesVm(garden, listOf(ruff, noPush), linux = false)
        snap("project-rules-no-linux", heightDp = 1000) { ProjectRulesRoute(garden.id, onBack = {}, onOpenLinux = {}, viewModel = vm) }
    }

    /** After a seal failure: every rule suspended, with the banner. */
    @Test
    fun rulesSuspended() {
        val (garden, _, _) = seed()
        val vm = rulesVm(garden, listOf(ruff, tests, noPush).map { it.copy(suspended = true) })
        snap("project-rules-suspended", heightDp = 1200) { ProjectRulesRoute(garden.id, onBack = {}, onOpenLinux = {}, viewModel = vm) }
    }

    /** After a restore: the rules that run a command wait for the user, the one that blocks goes on. */
    @Test
    fun rulesRestored() {
        val (garden, _, _) = seed()
        val vm = rulesVm(garden, listOf(ruff, tests).map { it.copy(suspended = true, restored = true) } + noPush)
        snap("project-rules-restored", heightDp = 1200) { ProjectRulesRoute(garden.id, onBack = {}, onOpenLinux = {}, viewModel = vm) }
    }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "+ar")
    fun rulesRestoredArabic() {
        val (garden, _, _) = seed()
        val vm = rulesVm(garden, listOf(ruff, tests).map { it.copy(suspended = true, restored = true) } + noPush)
        snap("project-rules-restored-arabic", heightDp = 1200) { ProjectRulesRoute(garden.id, onBack = {}, onOpenLinux = {}, viewModel = vm) }
    }

    @Test
    fun ruleEditorRestored() {
        val (garden, _, _) = seed()
        val restored = ruff.copy(suspended = true, restored = true)
        val vm = rulesVm(garden, listOf(restored))
        vm.edit(restored)
        snap("project-rule-editor-restored", heightDp = 1400) { ProjectRulesRoute(garden.id, onBack = {}, onOpenLinux = {}, viewModel = vm) }
    }

    @Test
    fun ruleEditorAfterEdit() {
        val (garden, _, _) = seed()
        val vm = rulesVm(garden, listOf(ruff))
        vm.edit(ruff)
        snap("project-rule-editor-after-edit", heightDp = 1400) { ProjectRulesRoute(garden.id, onBack = {}, onOpenLinux = {}, viewModel = vm) }
    }

    @Test
    fun ruleEditorBeforeFinish() {
        val (garden, _, _) = seed()
        val vm = rulesVm(garden, listOf(tests))
        vm.edit(tests)
        snap("project-rule-editor-before-finish", heightDp = 1400) { ProjectRulesRoute(garden.id, onBack = {}, onOpenLinux = {}, viewModel = vm) }
    }

    @Test
    fun ruleEditorBeforeCommand() {
        val (garden, _, _) = seed()
        val vm = rulesVm(garden, listOf(noPush))
        vm.edit(noPush)
        snap("project-rule-editor-before-command", heightDp = 1400) { ProjectRulesRoute(garden.id, onBack = {}, onOpenLinux = {}, viewModel = vm) }
    }

    /** A new rule: nothing filled in yet, so Save waits and says what's missing. */
    @Test
    fun ruleEditorNew() {
        val (garden, _, _) = seed()
        val vm = rulesVm(garden, emptyList())
        vm.add()
        snap("project-rule-editor-new", heightDp = 1400) { ProjectRulesRoute(garden.id, onBack = {}, onOpenLinux = {}, viewModel = vm) }
    }

    /** A suspended rule's editor: read it, then Resume. */
    @Test
    fun ruleEditorSuspended() {
        val (garden, _, _) = seed()
        val suspended = ruff.copy(suspended = true)
        val vm = rulesVm(garden, listOf(suspended))
        vm.edit(suspended)
        snap("project-rule-editor-suspended", heightDp = 1400) { ProjectRulesRoute(garden.id, onBack = {}, onOpenLinux = {}, viewModel = vm) }
    }

    @Test
    fun editorExisting() {
        val (garden, _, _) = seed()
        val owner = editor(garden.id)
        snapAfter("project-editor-edit", emptyList(), heightDp = 2200, activity = HiltHostActivity::class.java) { Editor(owner, garden.id) }
    }

    /** The editor with "Same provider only" for backup models (#850), saved as it changes, under the snapshots switch. */
    @Test
    fun editorBackupsSameProvider() {
        val (garden, _, _) = seed()
        runBlocking {
            graph.settingsRepository.setFallbackModels(listOf(dev.locus.core.model.ModelRef("r", "deepseek/deepseek-chat-v3.1")))
            graph.settingsRepository.setProjectBackupUse(garden.id, dev.locus.core.model.BackupUse.SAME_PROVIDER)
        }
        val owner = editor(garden.id)
        snapAfter("project-editor-backups-same", emptyList(), heightDp = 2600, activity = HiltHostActivity::class.java) { Editor(owner, garden.id) }
    }

    /** The section alone, for each choice; with no backup model set up it says so and links to Settings → Models. */
    @Test
    fun editorBackupsSection() {
        for (use in dev.locus.core.model.BackupUse.entries) {
            val name = "project-editor-backups-" + use.name.lowercase().replace('_', '-')
            snap(name, heightDp = 420) { OnPage { ProjectBackupRow(use, noBackups = false, onPick = {}); ProjectBackupNote(noBackups = false) } }
        }
        snap("project-editor-backups-none-set-up", heightDp = 520) {
            OnPage { ProjectBackupRow(dev.locus.core.model.BackupUse.LIST, noBackups = true, onPick = {}); ProjectBackupNote(noBackups = true) }
        }
    }

    /** A part of the editor on its page, as the screen's scaffold puts it. */
    @Composable
    private fun OnPage(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) =
        androidx.compose.material3.Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.background) {
            androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.padding(dev.locus.core.designsystem.Spacing.lg), content = content)
        }

    /** Its sheet: the three choices, each with what it means. */
    @Test
    fun editorBackupsSheet() = snapAfter("project-editor-backups-sheet", listOf(Step.Tap("Backups for this project")), heightDp = 900) {
        OnPage { ProjectBackupRow(dev.locus.core.model.BackupUse.NONE, noBackups = false, onPick = {}) }
    }

    /** "Snapshot before shell commands" on (docs/design/shell-snapshots.md): the switch, what it means, and its limits. */
    @Test
    fun editorSnapshotsOn() {
        val (garden, _, _) = seed()
        runBlocking { graph.settingsRepository.setShellSnapshots(garden.id, true) }
        val owner = editor(garden.id)
        snapAfter("project-editor-snapshots-on", emptyList(), heightDp = 2200, activity = HiltHostActivity::class.java) { Editor(owner, garden.id) }
    }
}
