package dev.locus

import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SceneStrategyScope
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Home's list and its chat side by side at expanded width, every other screen alone (docs/design/adaptive-layout.md):
 * which scene a back stack makes, what picking a chat on home does to the stack, and where back goes.
 */
class ListDetailScenesTest {

    /** An entry as MainActivity's entry provider makes it: home and chats carry their pane role. */
    private fun entry(key: NavKey): NavEntry<NavKey> = NavEntry(
        key,
        contentKey = key.toString(),
        metadata = when (key) {
            ConversationsRoute -> ListDetail.list
            is ChatRoute -> ListDetail.detail
            else -> emptyMap()
        },
    ) {}

    private fun scene(expanded: Boolean, vararg keys: NavKey): Scene<NavKey> {
        val entries = keys.map(::entry)
        val strategies: List<SceneStrategy<NavKey>> = listOf(ListDetailSceneStrategy(expanded), CappedSceneStrategy())
        val scope = SceneStrategyScope<NavKey>()
        return strategies.firstNotNullOf { with(it) { scope.calculateScene(entries) } }
    }

    private fun Scene<NavKey>.shown(): List<String> = entries.map { it.contentKey.toString() }
    private fun Scene<NavKey>.under(): List<String> = previousEntries.map { it.contentKey.toString() }

    @Test
    fun `at expanded width home and the chat opened from it are one scene`() {
        val s = scene(expanded = true, ConversationsRoute, ChatRoute("a"))
        assertIs<ListDetailScene<NavKey>>(s)
        assertEquals(listOf(ConversationsRoute.toString(), ChatRoute("a").toString()), s.shown())
        // Nothing under home: back leaves the app, as from home alone.
        assertEquals(emptyList(), s.under())
    }

    @Test
    fun `home alone at expanded width gets the empty chat pane`() {
        val s = scene(expanded = true, ConversationsRoute)
        assertIs<ListDetailScene<NavKey>>(s)
        assertEquals(listOf(ConversationsRoute.toString()), s.shown())
    }

    @Test
    fun `picking another chat keeps the scene, so the list doesn't move`() {
        assertEquals(scene(true, ConversationsRoute, ChatRoute("a")).key, scene(true, ConversationsRoute, ChatRoute("b")).key)
        assertEquals(scene(true, ConversationsRoute).key, scene(true, ConversationsRoute, ChatRoute("b")).key)
    }

    @Test
    fun `compact and medium widths show one screen at a time, as before`() {
        val s = scene(expanded = false, ConversationsRoute, ChatRoute("a"))
        assertIs<CappedScene<NavKey>>(s)
        assertEquals(listOf(ChatRoute("a").toString()), s.shown())
        assertEquals(listOf(ConversationsRoute.toString()), s.under())
        assertIs<CappedScene<NavKey>>(scene(expanded = false, ConversationsRoute))
    }

    @Test
    fun `a chat opened from anything but home is a screen of its own`() {
        // From Tasks, and a chat opened from another chat (a fork, a notification over it).
        assertIs<CappedScene<NavKey>>(scene(true, ConversationsRoute, TasksRoute, ChatRoute("a")))
        assertIs<CappedScene<NavKey>>(scene(true, ConversationsRoute, ChatRoute("a"), ChatRoute("b")))
        // Other screens on top of the pair are alone too; under them, the pair is a scene again.
        val settings = scene(true, ConversationsRoute, ChatRoute("a"), SettingsRoute())
        assertIs<CappedScene<NavKey>>(settings)
        val keys = arrayOf<NavKey>(ConversationsRoute, ChatRoute("a"))
        assertEquals(scene(true, *keys).shown(), settings.under())
    }

    @Test
    fun `back from the pair goes to the screen under home, not to home with an empty pane`() {
        val backStack = mutableListOf(SettingsRoute(), ConversationsRoute, ChatRoute("a"))
        val s = scene(true, *backStack.toTypedArray())
        assertEquals(listOf(SettingsRoute().toString()), s.under())
        // NavDisplay calls onBack (MainActivity's pop) once for each back-stack entry above the previous entries.
        var finished = false
        repeat(backStack.size - s.previousEntries.size) { AppNavigation.back(backStack) { finished = true } }
        assertEquals(listOf<NavKey>(SettingsRoute()), backStack)
        assertEquals(false, finished)
    }

    @Test
    fun `picking a chat beside home replaces the open one, elsewhere it opens on top`() {
        val twoPane = mutableListOf<NavKey>(ConversationsRoute)
        AppNavigation.openFromHome(twoPane, ChatRoute("a"), twoPane = true)
        AppNavigation.openFromHome(twoPane, ChatRoute("b"), twoPane = true)
        AppNavigation.openFromHome(twoPane, ChatRoute("b", focusMessageId = "m1"), twoPane = true)
        assertEquals(listOf(ConversationsRoute, ChatRoute("b", focusMessageId = "m1", focusAsk = 1)), twoPane)
        // The same search result again, after scrolling away: it jumps again.
        AppNavigation.openFromHome(twoPane, ChatRoute("b", focusMessageId = "m1"), twoPane = true)
        assertEquals(listOf(ConversationsRoute, ChatRoute("b", focusMessageId = "m1", focusAsk = 2)), twoPane)

        // A phone or a foldable: each pick opens on top, as before.
        val onePane = mutableListOf<NavKey>(ConversationsRoute)
        AppNavigation.openFromHome(onePane, ChatRoute("a"), twoPane = false)
        assertEquals(listOf(ConversationsRoute, ChatRoute("a")), onePane)
        // A second tap while the chat opens doesn't open it twice.
        AppNavigation.openFromHome(onePane, ChatRoute("a"), twoPane = false)
        assertEquals(listOf(ConversationsRoute, ChatRoute("a")), onePane)
    }

    @Test
    fun `tapping the chat already open beside home keeps its screen, voice mode too`() {
        val backStack = mutableListOf<NavKey>(ConversationsRoute, ChatRoute("a", voice = true))
        AppNavigation.openFromHome(backStack, ChatRoute("a"), twoPane = true)
        assertEquals(listOf(ConversationsRoute, ChatRoute("a", voice = true)), backStack)
        // A search hit in that chat still jumps to its message.
        AppNavigation.openFromHome(backStack, ChatRoute("a", focusMessageId = "m2"), twoPane = true)
        assertEquals(listOf(ConversationsRoute, ChatRoute("a", focusMessageId = "m2", voice = true, focusAsk = 1)), backStack)
        // An agent's chat by its old route is the same chat.
        val agent = mutableListOf(ConversationsRoute, ExternalChatRoute("x"))
        AppNavigation.openFromHome(agent, ChatRoute("x"), twoPane = true)
        assertEquals(listOf(ConversationsRoute, ExternalChatRoute("x")), agent)
        AppNavigation.openFromHome(agent, ChatRoute("a"), twoPane = true)
        assertEquals(listOf(ConversationsRoute, ChatRoute("a")), agent)
    }

    @Test
    fun `only the chat beside home is replaced`() {
        // A stack that doesn't end with home and its chat shows no list to pick from; a pick there still only adds.
        val backStack = mutableListOf(ConversationsRoute, TasksRoute, ChatRoute("a"))
        AppNavigation.openFromHome(backStack, ChatRoute("b"), twoPane = true)
        assertEquals(listOf(ConversationsRoute, TasksRoute, ChatRoute("a"), ChatRoute("b")), backStack)
    }

    @Test
    fun `pane roles decide how many entries the two panes take`() {
        assertEquals(1, ListDetail.shown(listOf(PaneRole.List)))
        assertEquals(2, ListDetail.shown(listOf(PaneRole.List, PaneRole.Detail)))
        assertEquals(2, ListDetail.shown(listOf(null, PaneRole.List, PaneRole.Detail)))
        assertNull(ListDetail.shown(listOf(PaneRole.Detail)))
        assertNull(ListDetail.shown(listOf(PaneRole.List, null, PaneRole.Detail)))
        assertNull(ListDetail.shown(listOf(PaneRole.List, PaneRole.Detail, PaneRole.Detail)))
        assertNull(ListDetail.shown(emptyList()))
    }

    @Test
    fun `deleting on home the chat open beside it closes it, so the empty pane shows`() {
        val backStack = mutableListOf<NavKey>(ConversationsRoute, ChatRoute("a"))
        AppNavigation.closeDeleted(backStack, setOf("b"))
        assertEquals(listOf(ConversationsRoute, ChatRoute("a")), backStack)
        AppNavigation.closeDeleted(backStack, setOf("a", "b"))
        assertEquals(listOf<NavKey>(ConversationsRoute), backStack)
        // Home alone: nothing to close, and never home itself.
        AppNavigation.closeDeleted(backStack, setOf("a"))
        assertEquals(listOf<NavKey>(ConversationsRoute), backStack)
        // A chat that isn't beside home stays: it says itself that it's gone.
        val elsewhere = mutableListOf(ConversationsRoute, TasksRoute, ChatRoute("a"))
        AppNavigation.closeDeleted(elsewhere, setOf("a"))
        assertEquals(3, elsewhere.size)
    }

    @Test
    fun `crossing the two-pane size changes the layout, not the screen, so nothing slides in`() {
        val stack = arrayOf<NavKey>(ConversationsRoute, ChatRoute("a"))
        assertTrue(sameScreen(scene(true, *stack), scene(false, *stack)))
        assertTrue(sameScreen(scene(true, ConversationsRoute), scene(false, ConversationsRoute)))
        // Opening or leaving a screen still moves.
        assertFalse(sameScreen(scene(true, *stack), scene(true, ConversationsRoute, ChatRoute("a"), SettingsRoute())))
        assertFalse(sameScreen(scene(false, ConversationsRoute), scene(false, ConversationsRoute, ChatRoute("a"))))
    }

    @Test
    fun `home marks the chat open beside it, only while the two panes show`() {
        assertEquals("a", ListDetail.openChatId(listOf(ConversationsRoute, ChatRoute("a")), twoPane = true))
        assertEquals("a", ListDetail.openChatId(listOf(SettingsRoute(), ConversationsRoute, ChatRoute("a", focusMessageId = "m1")), twoPane = true))
        // One screen at a time (a phone, a foldable, a phone in landscape): no row is marked.
        assertNull(ListDetail.openChatId(listOf(ConversationsRoute, ChatRoute("a")), twoPane = false))
        // Home alone, or a chat that isn't beside home (opened from Tasks, over another chat, under another screen).
        assertNull(ListDetail.openChatId(listOf(ConversationsRoute), twoPane = true))
        assertNull(ListDetail.openChatId(listOf(ConversationsRoute, TasksRoute, ChatRoute("a")), twoPane = true))
        assertNull(ListDetail.openChatId(listOf(ConversationsRoute, ChatRoute("a"), ChatRoute("b")), twoPane = true))
        assertNull(ListDetail.openChatId(listOf(ConversationsRoute, ChatRoute("a"), SettingsRoute()), twoPane = true))
        assertNull(ListDetail.openChatId(emptyList(), twoPane = true))
    }

    @Test
    fun `closing a chat from inside it pops it while it's on top`() {
        var finished = 0
        val backStack = mutableListOf<NavKey>(ConversationsRoute, ChatRoute("a", focusMessageId = "m1"))
        AppNavigation.closeChat(backStack, "a") { finished++ }
        assertEquals(listOf<NavKey>(ConversationsRoute), backStack)
        assertEquals(0, finished)
        // The legacy route of an agent chat closes the same way.
        val legacy = mutableListOf<NavKey>(ConversationsRoute, ExternalChatRoute("x"))
        AppNavigation.closeChat(legacy, "x") { finished++ }
        assertEquals(listOf<NavKey>(ConversationsRoute), legacy)
        assertEquals(0, finished)
    }

    @Test
    fun `closing a chat that another chat replaced beside home changes nothing`() {
        // An agent chat's delete ends after the user picked another chat on home (openFromHome replaced it).
        val backStack = mutableListOf<NavKey>(ConversationsRoute, ChatRoute("a"))
        AppNavigation.openFromHome(backStack, ChatRoute("b"), twoPane = true)
        var finished = 0
        AppNavigation.closeChat(backStack, "a") { finished++ }
        assertEquals(listOf(ConversationsRoute, ChatRoute("b")), backStack)
        // Another screen on top of it: that screen stays too.
        val covered = mutableListOf(ConversationsRoute, ChatRoute("a"), SettingsRoute())
        AppNavigation.closeChat(covered, "a") { finished++ }
        assertEquals(listOf(ConversationsRoute, ChatRoute("a"), SettingsRoute()), covered)
        assertEquals(0, finished)
    }

    @Test
    fun `closing a chat that's already closed never leaves the app`() {
        // Deleted on home first (closeDeleted), then the chat's own delete ends: home alone stays.
        val backStack = mutableListOf<NavKey>(ConversationsRoute, ChatRoute("a"))
        AppNavigation.closeDeleted(backStack, setOf("a"))
        var finished = 0
        AppNavigation.closeChat(backStack, "a") { finished++ }
        assertEquals(listOf<NavKey>(ConversationsRoute), backStack)
        assertEquals(0, finished)
    }

    @Test
    fun `closing the only screen's chat leaves the app, as back does`() {
        // A chat opened with nothing under it: back from it closes the app, and so does closing it.
        var finished = 0
        val backStack = mutableListOf<NavKey>(ChatRoute("a"))
        AppNavigation.closeChat(backStack, "a") { finished++ }
        assertEquals(listOf<NavKey>(ChatRoute("a")), backStack)
        assertEquals(1, finished)
    }
}
