package dev.locus

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.stringResource
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavKey
import dev.locus.core.data.lock.AppLock
import dev.locus.core.ui.ChatLockGate
import dev.locus.core.ui.providerName
import dev.locus.feature.activity.ActivityRoute as ActivityScreen
import dev.locus.feature.activity.TimeRange
import dev.locus.feature.analytics.AnalyticsRoute as AnalyticsScreen
import dev.locus.feature.browser.BrowserRoute as BrowserScreen
import dev.locus.feature.chat.ChatGateNavigation
import dev.locus.feature.chat.UnifiedChatRoute
import dev.locus.feature.chat.ConversationsRoute as ConversationsScreen
import dev.locus.feature.chat.ProjectEditorRoute as ProjectEditorScreen
import dev.locus.feature.chat.ProjectRoute as ProjectScreen
import dev.locus.feature.chat.ProjectsRoute as ProjectsScreen
import dev.locus.feature.chat.agents.AgentsRoute as AgentsScreen
import dev.locus.feature.library.LibraryRoute as LibraryScreen
import dev.locus.feature.onboarding.OnboardingRoute as OnboardingScreen
import dev.locus.feature.onboarding.PersonaRoute as PersonaScreen
import dev.locus.feature.settings.SettingsRoute as SettingsScreen
import dev.locus.feature.settings.ondevice.OnDeviceModelScreen
import dev.locus.feature.settings.ondevice.OnDeviceModelsScreen
import dev.locus.feature.settings.ondevice.OnDeviceSearchScreen
import dev.locus.feature.tasks.TasksRoute as TasksScreen
import dev.locus.feature.workspace.WorkspaceRoute as WorkspaceScreen
import dev.locus.feature.workspace.linux.LinuxRoute as LinuxScreen
import dev.locus.feature.workspace.linux.health.LinuxHealthRoute as LinuxHealthScreen
import dev.locus.feature.workspace.linux.health.LinuxPackagesRoute as LinuxPackagesScreen
import dev.locus.feature.workspace.terminal.TerminalRoute as TerminalScreen

/*
 * MainActivity's screens, one function per area, each registering its routes with LocusNavigation's
 * NavDisplay. A screen opens another by adding its route to [backStack]; [pop] is back.
 */

/**
 * Home, the list of the list-detail layout ([ListDetail]); [askFocus] is read inside the screen, so a tile tap
 * recomposes home alone. [scenes]: whether a chat open beside home is there now, so a picked chat takes its place,
 * and Ctrl+K pressed in either pane.
 */
internal fun EntryProviderScope<NavKey>.homeEntry(backStack: MutableList<NavKey>, askFocus: () -> Int, scenes: AppScenes) {
    val twoPane = scenes.twoPane
    entry<ConversationsRoute>(metadata = ListDetail.list) {
        ConversationsScreen(
            onOpenConversation = { AppNavigation.openFromHome(backStack, ChatRoute(it), twoPane()) },
            onOpenSettings = { backStack.add(SettingsRoute()) },
            onOpenWorkspace = { backStack.add(WorkspaceRoute()) },
            onOpenLinux = { ScreenMoves.toLinux(backStack) },
            onOpenWorkspaceFile = { path -> backStack.add(WorkspaceRoute(openPath = path)) },
            onOpenActivity = { backStack.add(ActivityRoute()) },
            onOpenLibrary = { backStack.add(LibraryRoute()) },
            onOpenTasks = { backStack.add(TasksRoute) },
            onOpenAnalytics = { backStack.add(AnalyticsRoute) },
            onOpenMessage = { id, messageId -> AppNavigation.openFromHome(backStack, ChatRoute(id, focusMessageId = messageId), twoPane()) },
            onOpenProjects = { backStack.add(ProjectsRoute) },
            onOpenProject = { backStack.add(ProjectRoute(it)) },
            onNewProject = { backStack.add(ProjectEditRoute()) },
            onOpenAgentIdentity = { backStack.add(PersonaRoute) },
            onOpenAgents = { backStack.add(AgentsRoute()) },
            onOpenTerminalCommand = { backStack.add(TerminalCommandRoute(it)) },
            askFocusKey = askFocus(),
            searchKey = scenes.keys.search,
            onCloseChats = { ids -> AppNavigation.closeDeleted(backStack, ids) },
            // The back stack is snapshot state: home recomposes as a chat opens or closes beside it.
            openChatId = ListDetail.openChatId(backStack, twoPane()),
        )
    }
}

/** Projects, one project, its editor and its rules (docs/design/projects.md). */
internal fun EntryProviderScope<NavKey>.projectEntries(backStack: MutableList<NavKey>, pop: () -> Unit) {
    entry<ProjectsRoute> {
        ProjectsScreen(
            onBack = pop,
            onOpenProject = { backStack.add(ProjectRoute(it)) },
            onNewProject = { backStack.add(ProjectEditRoute()) },
        )
    }
    entry<ProjectRoute> { key ->
        ProjectScreen(
            projectId = key.projectId,
            onBack = pop,
            onOpenChat = { AppNavigation.openChat(backStack, it) },
            onEdit = { backStack.add(ProjectEditRoute(key.projectId)) },
            onOpenAgents = { backStack.add(AgentsRoute(key.projectId)) },
        )
    }
    entry<ProjectEditRoute> { key ->
        ProjectEditorScreen(
            projectId = key.projectId,
            onBack = pop,
            onSaved = { id -> ScreenMoves.projectSaved(backStack, key.projectId, id, pop) },
            onDeleted = { ScreenMoves.projectDeleted(backStack, key.projectId) },
            onOpenRules = { id -> backStack.add(ProjectRulesRoute(id)) },
        )
    }
    entry<ProjectRulesRoute> { key ->
        dev.locus.feature.chat.ProjectRulesRoute(
            projectId = key.projectId,
            onBack = pop,
            onOpenLinux = { ScreenMoves.toLinux(backStack) },
        )
    }
}

/** A chat, and what opens from it or lists chats: the browser, Library, Tasks and Insights. */
internal fun EntryProviderScope<NavKey>.chatEntries(
    backStack: MutableList<NavKey>,
    pop: () -> Unit,
    appLock: AppLock,
    handDraft: (chatId: String, draft: String) -> Unit,
) {
    // A locked chat asks for authentication first, however it was opened (docs/design/app-lock.md). Any chat id
    // goes through the gate, which opens Locus's chat or a coding agent's (docs/design/unified-agent-chats.md).
    // Opened from home, it is the detail beside home's list at expanded width (ListDetail).
    entry<ChatRoute>(clazzContentKey = { chatContentKey(it.conversationId) }, metadata = ListDetail.detail) { key ->
        ChatOnScreen(key.conversationId)
        // Closed from inside (a delete, a gone chat's Back, a declined unlock): only while it's still on top.
        val close = { AppNavigation.closeChat(backStack, key.conversationId) { pop() } }
        ChatLockGate(appLock, key.conversationId, onBack = close) {
            UnifiedChatRoute(
                conversationId = key.conversationId,
                navigation = chatNavigation(backStack, close, handDraft),
                draft = key.draft,
                focusMessageId = key.focusMessageId,
                focusAsk = key.focusAsk,
                startVoice = key.voice,
            )
        }
    }
    entry<BrowserRoute> { key ->
        BrowserScreen(
            onBack = pop,
            standalone = key.standalone,
            openUrl = key.url,
            onOpenSavedLogins = { backStack.add(SettingsRoute(dev.locus.core.model.SettingsDestination.Logins)) },
        )
    }
    entry<LibraryRoute> { key ->
        LibraryScreen(
            onBack = pop, initialTab = key.tab, initialTemplate = key.template, onOpenChat = { AppNavigation.openChat(backStack, it) },
            suggestMemories = key.suggestMemories, openMemory = key.memory, onOpenLinux = { ScreenMoves.toLinux(backStack) },
        )
    }
    entry<TasksRoute> { TasksScreen(onBack = pop, onOpenChat = { AppNavigation.openChat(backStack, it) }) }
    entry<AnalyticsRoute> {
        AnalyticsScreen(
            onBack = pop,
            onOpenConversation = { AppNavigation.openChat(backStack, it) },
            providerName = { r, name -> r.providerName(name) },
            onOpenLimits = { backStack.add(UsageLimitsRoute()) },
            onOpenFailures = { days -> backStack.add(ScreenMoves.failures(days)) },
        )
    }
    entry<UsageLimitsRoute> { key ->
        dev.locus.feature.analytics.limits.UsageLimitsRoute(
            onBack = pop,
            // Back to Insights when it opened this page, else Insights on top.
            onOpenInsights = { if (backStack.getOrNull(backStack.lastIndex - 1) == AnalyticsRoute) pop() else backStack.add(AnalyticsRoute) },
            onOpenAgents = { backStack.add(AgentsRoute()) },
            providerName = { r, name -> r.providerName(name) },
            firstProvider = key.providerId,
            firstAgent = key.agentId,
            agentHost = key.host,
        )
    }
}

/** Settings and the on-device model screens. */
internal fun EntryProviderScope<NavKey>.settingsEntries(backStack: MutableList<NavKey>, pop: () -> Unit) {
    entry<SettingsRoute> { key ->
        SettingsScreen(
            initialPage = key.page,
            onBack = pop,
            onOpenConnectors = { backStack.add(LibraryRoute(tab = 2)) },
            onUseMcpTemplate = { backStack.add(LibraryRoute(tab = 2, template = it)) },
            onOpenAgentSetup = { backStack.add(PersonaRoute) },
            onRunSetup = { backStack.add(OnboardingRoute) },
            onOpenLinux = { backStack.add(LinuxHealthRoute) },
            onOpenOnDeviceModels = { backStack.add(OnDeviceModelsRoute) },
            onOpenActivity = { backStack.add(ActivityRoute()) },
            onOpenAgents = { backStack.add(AgentsRoute()) },
            // After an import: Library → Memory with the suggestion sheet open (docs/design/import-chats.md).
            onSuggestMemories = { backStack.add(LibraryRoute(tab = 0, suggestMemories = true)) },
        )
    }
    entry<OnDeviceModelsRoute> {
        OnDeviceModelsScreen(
            dev.locus.feature.settings.ondevice.OnDeviceNavigation(
                back = pop,
                search = { backStack.add(OnDeviceSearchRoute()) },
                model = { backStack.add(OnDeviceModelRoute(it.encode())) },
            ),
        )
    }
    entry<OnDeviceSearchRoute> { key ->
        OnDeviceSearchScreen(onBack = pop, onOpen = { backStack.add(OnDeviceModelRoute(it.encode())) }, query = key.query)
    }
    entry<OnDeviceModelRoute> { key ->
        val model = dev.locus.feature.settings.ondevice.ModelKey.parse(key.key)
        if (model == null) {
            LaunchedEffect(key) { pop() }
        } else {
            OnDeviceModelScreen(model, onBack = pop, onOpenChat = { AppNavigation.openChat(backStack, it) }, onSearch = { backStack.add(OnDeviceSearchRoute(it)) })
        }
    }
}

/**
 * The Workspace, Linux with its health and packages, and the terminal. [newChat] creates a chat and calls back
 * with its id (ShareViewModel.newChat).
 */
internal fun EntryProviderScope<NavKey>.workspaceEntries(
    backStack: MutableList<NavKey>,
    pop: () -> Unit,
    newChat: (open: (conversationId: String) -> Unit) -> Unit,
) {
    entry<WorkspaceRoute> { key ->
        WorkspaceScreen(
            onBack = pop,
            onOpenTerminal = { backStack.add(TerminalRoute) },
            onOpenBrowser = { backStack.add(BrowserRoute(standalone = true)) },
            onOpenLinux = { backStack.add(LinuxRoute) },
            openPath = key.openPath,
            openLine = key.openLine,
            openTrash = key.openTrash,
        )
    }
    val toLinux: () -> Unit = { ScreenMoves.toLinux(backStack) }
    entry<LinuxRoute> {
        LinuxScreen(onBack = pop, onOpenTerminal = { backStack.add(TerminalRoute) }, onOpenHealth = { backStack.add(LinuxHealthRoute) })
    }
    entry<LinuxHealthRoute> {
        LinuxHealthScreen(
            onBack = pop,
            onOpenTerminal = { backStack.add(TerminalRoute) },
            onSetUpLinux = toLinux,
            onOpenPackages = { backStack.add(LinuxPackagesRoute) },
        )
    }
    entry<LinuxPackagesRoute> {
        LinuxPackagesScreen(onBack = pop, onOpenTerminal = { backStack.add(TerminalRoute) }, onSetUpLinux = toLinux)
    }
    entry<TerminalCommandRoute> { key ->
        TerminalScreen(
            onBack = pop,
            onAsk = { draft -> newChat { id -> backStack.add(ChatRoute(id, draft)) } },
            onInstallLinux = { ScreenMoves.toLinux(backStack) },
            command = key.command,
        )
    }
    entry<TerminalRoute> {
        TerminalScreen(
            onBack = pop,
            // A new chat with the selection in its composer; the user decides whether to send it.
            onAsk = { draft -> newChat { id -> backStack.add(ChatRoute(id, draft)) } },
            onInstallLinux = { ScreenMoves.toLinux(backStack) },
        )
    }
}

/** Where a chat's links lead, for Locus's chats and agents' alike; [close] is its back, which closes only that chat.
 * [handDraft]: a draft for a chat that is open already goes to its box ([ShareViewModel.handDraft]). */
private fun chatNavigation(backStack: MutableList<NavKey>, close: () -> Unit, handDraft: (String, String) -> Unit) = ChatGateNavigation(
    onBack = close,
    onOpenBrowser = { backStack.add(BrowserRoute()) },
    onOpenTerminal = { backStack.add(TerminalRoute) },
    onOpenTerminalCommand = { backStack.add(TerminalCommandRoute(it)) },
    onOpenLinux = { ScreenMoves.toLinux(backStack) },
    onOpenChat = { id, draft -> AppNavigation.openChat(backStack, ChatRoute(id, draft), handDraft) },
    onOpenMovedDraft = { AppNavigation.returnToChat(backStack, it) },
    onOpenProject = { backStack.add(ProjectRoute(it)) },
    onEditProject = { backStack.add(ProjectEditRoute(it)) },
    onOpenActivity = { f -> backStack.add(ScreenMoves.taskActivity(f)) },
    // A sent file's Open, or a file an agent's tool call is about: the Workspace's viewer, at its line; back returns here.
    onOpenWorkspaceFile = { path, line -> backStack.add(WorkspaceRoute(openPath = path, openLine = line)) },
    // A sync conflict banner's Open trash: the Workspace's trash, where Restore is; back returns here.
    onOpenWorkspaceTrash = { backStack.add(WorkspaceRoute(openTrash = true)) },
    // The model sheet's coding agents (docs/design/unified-agent-chats.md): set them up there.
    onOpenAgents = { backStack.add(AgentsRoute(it)) },
    // A "Noted" row's Edit: Library → Memory at that note, or at About you (docs/design/learning.md).
    onOpenMemory = { memory -> backStack.add(LibraryRoute(tab = 0, memory = memory)) },
    // "Repeat as a task" and a task_draft card's Review: Tasks opens a new task's sheet on what the chat left for it.
    onOpenTasks = { AppNavigation.openTasks(backStack) },
    // A reply's source (docs/design/web-sources.md): the user's own browsing, so the chat's agent session is left as it was.
    onOpenWebPage = { url -> backStack.add(BrowserRoute(standalone = true, url = url)) },
)

/** Coding agents and the chats with them (docs/design/external-agents.md). */
internal fun EntryProviderScope<NavKey>.agentEntries(
    backStack: MutableList<NavKey>,
    pop: () -> Unit,
    appLock: AppLock,
    handDraft: (chatId: String, draft: String) -> Unit,
) {
    entry<AgentsRoute> { key ->
        AgentsScreen(
            projectId = key.projectId,
            onBack = pop,
            // An agent chat opens like any chat: through the gate and the lock (docs/design/unified-agent-chats.md).
            onOpenChat = { AppNavigation.openChat(backStack, it) },
            onOpenTerminal = { backStack.add(TerminalCommandRoute(it)) },
            onOpenLinux = { ScreenMoves.toLinux(backStack) },
        )
    }
    // The old route of an agent chat, kept for saved back stacks: the same gate and lock as ChatRoute.
    entry<ExternalChatRoute>(clazzContentKey = { chatContentKey(it.chatId) }) { key ->
        ChatOnScreen(key.chatId)
        val close = { AppNavigation.closeChat(backStack, key.chatId) { pop() } }
        ChatLockGate(appLock, key.chatId, onBack = close) {
            UnifiedChatRoute(conversationId = key.chatId, navigation = chatNavigation(backStack, close, handDraft))
        }
    }
}

/**
 * [chatId]'s chat is on screen while this entry is started (docs/design/needs-you.md): its "needs you" asks show as
 * the banner rather than notifications, a run ending there posts no "finished", and its finished and tap-to-continue
 * notifications go as it opens.
 */
@androidx.compose.runtime.Composable
private fun ChatOnScreen(chatId: String) {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    androidx.lifecycle.compose.LifecycleStartEffect(chatId) {
        dev.locus.core.data.attention.ChatPresence.shown(context, chatId)
        onStopOrDispose { dev.locus.core.data.attention.ChatPresence.hidden(chatId) }
    }
}

/** Activity: everything, one chat's, one task's from its receipt, or what failed from Insights. */
internal fun EntryProviderScope<NavKey>.activityEntry(backStack: MutableList<NavKey>, pop: () -> Unit, appLock: AppLock) {
    entry<ActivityRoute> { key ->
        val task = key.taskSince?.let { since ->
            key.conversationId?.let { chat ->
                dev.locus.core.model.TaskActivityFilter(
                    chat, since, key.taskUntil ?: Long.MAX_VALUE,
                    key.taskDecisions.mapNotNull { n -> dev.locus.core.model.ApprovalDecision.entries.firstOrNull { it.name == n } }.toSet(),
                    key.taskLabel ?: stringResource(R.string.app_activity_this_task),
                )
            }
        }
        // Activity narrowed to one chat shows what it did, so a locked chat's asks first too.
        val chat = key.conversationId
        if (chat != null) {
            ChatLockGate(appLock, chat, onBack = pop) {
                ActivityScreen(onBack = pop, onOpenConversation = { AppNavigation.openChat(backStack, it) }, conversationId = chat, task = task)
            }
        } else {
            val failedIn = if (key.lastWeek) TimeRange.Week else TimeRange.All
            ActivityScreen(
                onBack = pop, onOpenConversation = { AppNavigation.openChat(backStack, it) }, conversationId = null, task = task,
                failedIn = failedIn.takeIf { key.failed },
            )
        }
    }
}

/** First-run setup (also re-run from Settings) and the agent's identity. */
internal fun EntryProviderScope<NavKey>.setupEntries(backStack: MutableList<NavKey>, pop: () -> Unit) {
    entry<OnboardingRoute> {
        OnboardingScreen(
            onOpenWorkspace = { backStack.add(WorkspaceRoute()) },
            onFinish = { chatId -> ScreenMoves.finishSetup(backStack, chatId) },
            onExit = pop,
        )
    }
    entry<PersonaRoute> { PersonaScreen(onBack = pop) }
}
