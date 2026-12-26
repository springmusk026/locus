package dev.locus

import androidx.navigation3.runtime.NavKey
import dev.locus.core.model.SettingsDestination
import dev.locus.core.ui.UsageTarget
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals

/** The back-stack moves behind Locus's ways in: shortcuts, the tile, widgets, notifications and Settings links. */
class AppNavigationTest {
    private fun stack(vararg keys: NavKey): MutableList<NavKey> = mutableListOf(*keys)

    /** A [AppNavigation.launch] whose new chat is [id], as ShareViewModel.newChat returns once the chat exists. */
    private fun launch(backStack: MutableList<NavKey>, action: String, id: String = "new", twoPane: Boolean = false): Int {
        var focused = 0
        runBlocking { AppNavigation.launch(backStack, action, newChat = { id }, focusAsk = { focused++ }, twoPane = twoPane) }
        return focused
    }

    @Test
    fun `the tile and the assist gesture go home with the ask bar focused`() {
        val backStack = stack(ConversationsRoute, ChatRoute("a"), WorkspaceRoute(), TerminalRoute)
        assertEquals(1, launch(backStack, LaunchActions.ASK))
        assertEquals(listOf<NavKey>(ConversationsRoute), backStack)
        // The assist gesture resolves to the same action.
        assertEquals(LaunchActions.ASK, LaunchActions.resolve(android.content.Intent.ACTION_ASSIST))
    }

    @Test
    fun `the Needs you widget's header goes home, where Needs you is, without the ask bar`() {
        val backStack = stack(ConversationsRoute, ChatRoute("a"), SettingsRoute())
        assertEquals(0, launch(backStack, LaunchActions.NEEDS_YOU))
        assertEquals(listOf<NavKey>(ConversationsRoute), backStack)
        assertEquals(LaunchActions.NEEDS_YOU, LaunchActions.resolve(LaunchActions.NEEDS_YOU))
    }

    @Test
    fun `with two panes, the tile, the assist gesture and Needs you keep the chat open beside home`() {
        val beside = stack(ConversationsRoute, ChatRoute("a", voice = true))
        assertEquals(1, launch(beside, LaunchActions.ASK, twoPane = true))
        assertEquals(listOf<NavKey>(ConversationsRoute, ChatRoute("a", voice = true)), beside)
        assertEquals(0, launch(beside, LaunchActions.NEEDS_YOU, twoPane = true))
        assertEquals(listOf<NavKey>(ConversationsRoute, ChatRoute("a", voice = true)), beside)

        // Screens over the pair close; the chat beside home stays.
        val over = stack(ConversationsRoute, ChatRoute("a"), SettingsRoute(), TerminalRoute)
        launch(over, LaunchActions.NEEDS_YOU, twoPane = true)
        assertEquals(listOf<NavKey>(ConversationsRoute, ChatRoute("a")), over)

        // Nothing beside home to keep: home alone, as on a phone.
        val tasks = stack(ConversationsRoute, TasksRoute, ChatRoute("a"))
        launch(tasks, LaunchActions.ASK, twoPane = true)
        assertEquals(listOf<NavKey>(ConversationsRoute), tasks)
        val setup = stack(PersonaRoute, ChatRoute("a"))
        launch(setup, LaunchActions.NEEDS_YOU, twoPane = true)
        assertEquals(listOf<NavKey>(ConversationsRoute), setup)
    }

    @Test
    fun `home replaces a bottom entry that isn't home`() {
        // A back stack that started on another screen (setup re-run, a restored stack) still ends on home alone.
        val backStack = stack(PersonaRoute, SettingsRoute())
        AppNavigation.home(backStack)
        assertEquals(listOf<NavKey>(ConversationsRoute), backStack)
    }

    @Test
    fun `new chat and voice shortcuts open the chat they created`() {
        val backStack = stack(ConversationsRoute)
        assertEquals(0, launch(backStack, LaunchActions.NEW_CHAT, id = "c1"))
        launch(backStack, LaunchActions.VOICE, id = "c2")
        assertEquals(listOf(ConversationsRoute, ChatRoute("c1"), ChatRoute("c2", voice = true)), backStack)
    }

    @Test
    fun `screens opened from outside aren't stacked twice`() {
        val backStack = stack(ConversationsRoute)
        repeat(2) { launch(backStack, LaunchActions.WORKSPACE) }
        assertEquals(listOf(ConversationsRoute, WorkspaceRoute()), backStack)
        repeat(2) { launch(backStack, LaunchActions.INSIGHTS) }
        repeat(2) { launch(backStack, LaunchActions.UPDATES) }
        assertEquals(
            listOf(ConversationsRoute, WorkspaceRoute(), AnalyticsRoute, SettingsRoute(SettingsDestination.About)),
            backStack,
        )
        // The text-selection sheet's "Set up a model" opens Settings → Models.
        repeat(2) { launch(backStack, LaunchActions.MODELS) }
        assertEquals(SettingsRoute(SettingsDestination.Models), backStack.last())
        assertEquals(5, backStack.size)
        // A Workspace opened on a file is another screen: the shortcut's plain Workspace goes on top of it.
        val onFile = stack(ConversationsRoute, WorkspaceRoute(openPath = "notes.md"))
        launch(onFile, LaunchActions.WORKSPACE)
        assertEquals(listOf(ConversationsRoute, WorkspaceRoute(openPath = "notes.md"), WorkspaceRoute()), onFile)
    }

    @Test
    fun `a notification opens its chat unless that chat is on screen`() {
        val backStack = stack(ConversationsRoute, ChatRoute("a", draft = "hi"))
        AppNavigation.openChat(backStack, "a")
        assertEquals(2, backStack.size)
        AppNavigation.openChat(backStack, "b")
        assertEquals(ChatRoute("b"), backStack.last())
        // The same chat further down the stack comes up, however it was opened: never a second screen of it.
        AppNavigation.openChat(backStack, "a")
        assertEquals(listOf(ConversationsRoute, ChatRoute("b"), ChatRoute("a", draft = "hi")), backStack)
        val agents = stack(ConversationsRoute, ExternalChatRoute("x"), WorkspaceRoute())
        AppNavigation.openChat(agents, "x")
        assertEquals(listOf(ConversationsRoute, WorkspaceRoute(), ExternalChatRoute("x")), agents)
    }

    @Test
    fun `a chat that comes up leaves the screens above it open behind it, for Back`() {
        val editor = WorkspaceRoute()
        val backStack = stack(ConversationsRoute, ChatRoute("a"), ProjectRoute("p"), editor)
        AppNavigation.openChat(backStack, "a")
        assertEquals(listOf(ConversationsRoute, ProjectRoute("p"), editor, ChatRoute("a")), backStack)
        AppNavigation.back(backStack) { error("closed the app") }
        assertEquals(listOf(ConversationsRoute, ProjectRoute("p"), editor), backStack)
        repeat(2) { AppNavigation.back(backStack) { error("closed the app") } }
        assertEquals(listOf<NavKey>(ConversationsRoute), backStack)
    }

    @Test
    fun `a moved draft goes back to its chat when that chat is open further down, and what's between stays`() {
        val editor = WorkspaceRoute()
        val backStack = stack(ConversationsRoute, ChatRoute("a"), editor, ChatRoute("b"))
        AppNavigation.returnToChat(backStack, "a")
        assertEquals(listOf(ConversationsRoute, editor, ChatRoute("a")), backStack)
        AppNavigation.returnToChat(backStack, "c")
        assertEquals(listOf(ConversationsRoute, editor, ChatRoute("a"), ChatRoute("c")), backStack)
        // Undo of a move into a new chat, which is then deleted: it isn't left behind the source.
        AppNavigation.returnToChat(backStack, "a")
        assertEquals(listOf(ConversationsRoute, editor, ChatRoute("a")), backStack)
        AppNavigation.returnToChat(backStack, "a")
        assertEquals(3, backStack.size)
    }

    @Test
    fun `a draft for a chat that is open goes to its box, and a new chat opens with it`() {
        val handed = mutableListOf<Pair<String, String>>()
        val hand = { id: String, draft: String -> handed += id to draft }
        val backStack = stack(ConversationsRoute, ChatRoute("a", draft = "first"), ProjectRoute("p"))
        AppNavigation.openChat(backStack, ChatRoute("a", draft = "more"), hand)
        assertEquals(listOf(ConversationsRoute, ProjectRoute("p"), ChatRoute("a", draft = "first")), backStack)
        AppNavigation.openChat(backStack, ChatRoute("a", draft = "again"), hand)
        assertEquals(listOf("a" to "more", "a" to "again"), handed)
        AppNavigation.openChat(backStack, ChatRoute("new", draft = "hello"), hand)
        assertEquals(ChatRoute("new", draft = "hello"), backStack.last())
        assertEquals(2, handed.size)
    }

    @Test
    fun `an open chat asked for a message jumps to it, each time it's asked`() {
        val backStack = stack(ConversationsRoute, ChatRoute("a", draft = "hi", voice = true), SettingsRoute())
        repeat(2) { AppNavigation.openChat(backStack, ChatRoute("a", focusMessageId = "m1")) }
        assertEquals(listOf(ConversationsRoute, SettingsRoute(), ChatRoute("a", draft = "hi", focusMessageId = "m1", voice = true, focusAsk = 2)), backStack)
        // The old route of an agent's chat holds no message: the chat's own route takes its place.
        val agent = stack(ConversationsRoute, ExternalChatRoute("x"), TasksRoute)
        AppNavigation.openChat(agent, ChatRoute("x", focusMessageId = "m1"))
        assertEquals(listOf(ConversationsRoute, TasksRoute, ChatRoute("x", focusMessageId = "m1", focusAsk = 1)), agent)
    }

    @Test
    fun `a project, its chat and the project again leave one project behind the chat`() {
        val backStack = stack(ConversationsRoute, ProjectRoute("p"), ChatRoute("a"), ProjectRoute("p"))
        AppNavigation.openChat(backStack, "a")
        assertEquals(listOf(ConversationsRoute, ProjectRoute("p"), ChatRoute("a")), backStack)
    }

    @Test
    fun `a saved back stack with a chat open twice keeps the one nearest the top`() {
        val twice = stack(ConversationsRoute, ChatRoute("a"), ProjectRoute("p"), ChatRoute("a", draft = "hi"), SettingsRoute())
        twice.keepOneScreenPerChat()
        assertEquals(listOf(ConversationsRoute, ProjectRoute("p"), ChatRoute("a", draft = "hi"), SettingsRoute()), twice)
        // Two chats in turn, by either route.
        val turns = stack(ConversationsRoute, ChatRoute("b"), ExternalChatRoute("a"), ChatRoute("b"), ChatRoute("a"))
        turns.keepOneScreenPerChat()
        assertEquals(listOf(ConversationsRoute, ChatRoute("b"), ChatRoute("a")), turns)
        val fine = stack(ConversationsRoute, ProjectRoute("p"), ChatRoute("a"), ProjectRoute("p"))
        fine.keepOneScreenPerChat()
        assertEquals(4, fine.size)
    }

    @Test
    fun `a chat opens Tasks on top, or goes back to the Tasks it was opened from`() {
        val backStack = stack(ConversationsRoute, ChatRoute("a"))
        AppNavigation.openTasks(backStack)
        assertEquals(listOf(ConversationsRoute, ChatRoute("a"), TasksRoute), backStack)
        // Tasks → a run's chat → Review: back to that Tasks, so one screen takes the hand-off.
        val fromTasks = stack(ConversationsRoute, TasksRoute, ChatRoute("run"))
        AppNavigation.openTasks(fromTasks)
        assertEquals(listOf(ConversationsRoute, TasksRoute), fromTasks)
    }

    @Test
    fun `a chat's link to Usage and limits opens it at the chat's provider or agent, and back returns to the chat`() {
        val chat = stack(ConversationsRoute, ChatRoute("a"))
        repeat(2) { AppNavigation.openOnce(chat, UsageTarget(providerId = "or").route()) }
        assertEquals(listOf(ConversationsRoute, ChatRoute("a"), UsageLimitsRoute(providerId = "or")), chat)
        AppNavigation.back(chat) { error("closed the app") }
        assertEquals(listOf<NavKey>(ConversationsRoute, ChatRoute("a")), chat)
        // From Settings → Models, and for an agent's plan.
        val settings = stack(ConversationsRoute, SettingsRoute(SettingsDestination.Models))
        AppNavigation.openOnce(settings, UsageTarget().route())
        assertEquals(UsageLimitsRoute(), settings.last())
        AppNavigation.back(settings) { error("closed the app") }
        assertEquals<NavKey>(SettingsRoute(SettingsDestination.Models), settings.last())
        assertEquals(UsageLimitsRoute(agentId = "claude-acp"), UsageTarget(agentId = "claude-acp").route())
        assertEquals(UsageLimitsRoute(agentId = "codex-acp", host = "mac-mini"), UsageTarget(agentId = "codex-acp", host = "mac-mini").route())
    }

    @Test
    fun `settings links open their page, and on-device models as its own screen`() {
        assertEquals(SettingsRoute(SettingsDestination.Logins), AppNavigation.settingsLink(SettingsDestination.Logins))
        assertEquals(OnDeviceModelsRoute, AppNavigation.settingsLink(SettingsDestination.OnDeviceModels))
        val backStack = stack(ConversationsRoute, ChatRoute("a"))
        repeat(2) { AppNavigation.openOnce(backStack, AppNavigation.settingsLink(SettingsDestination.About)) }
        assertEquals(listOf(ConversationsRoute, ChatRoute("a"), SettingsRoute(SettingsDestination.About)), backStack)
    }

    @Test
    fun `only Locus's own launch actions are taken`() {
        LaunchActions.ALL.forEach { assertEquals(it, LaunchActions.resolve(it)) }
        assertEquals(null, LaunchActions.resolve(null))
        assertEquals(null, LaunchActions.resolve(android.content.Intent.ACTION_MAIN))
        assertEquals(null, LaunchActions.resolve("dev.locus.action.START_CHAT"))
        // An unknown action leaves the back stack alone.
        val backStack = stack(ConversationsRoute, ChatRoute("a"))
        launch(backStack, "dev.locus.action.SOMETHING_ELSE")
        assertEquals(listOf(ConversationsRoute, ChatRoute("a")), backStack)
    }

    @Test
    fun `back pops, and closes the app from the last screen`() {
        var finished = 0
        val backStack = stack(ConversationsRoute, ChatRoute("a"))
        AppNavigation.back(backStack) { finished++ }
        assertEquals(listOf<NavKey>(ConversationsRoute), backStack)
        assertEquals(0, finished)
        // The back stack is never emptied (NavDisplay needs an entry).
        AppNavigation.back(backStack) { finished++ }
        assertEquals(listOf<NavKey>(ConversationsRoute), backStack)
        assertEquals(1, finished)
    }
}
