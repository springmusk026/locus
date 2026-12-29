package dev.locus

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import androidx.navigation3.runtime.NavKey
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.agent.OpenChatLink
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.database.ExternalAgentChatEntity
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "Start in the last chat" (docs/design/app-start.md, #778): the screens Locus starts with after each chat and each way in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LastChatTest {
    @get:Rule val main = MainDispatcherRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val graph = TestGraph(scope)
    private val lock = AppLock.forTest(graph.settingsRepository, device = { true }, scope = scope)

    /** Locus's own tap from the launcher, as Android sends it. */
    private val icon get() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(ComponentName(context, MainActivity::class.java))

    @After
    fun stop() = scope.cancel()

    private fun lastChat() = LastChat(context, graph.settingsRepository, graph.conversations, lock, Dispatchers.IO)

    private suspend fun setting(on: Boolean) = graph.settingsRepository.setAppearance { it.copy(startInLastChat = on) }

    private suspend fun chat(temporary: Boolean = false) = graph.conversations.create(null, temporary = temporary).id

    private fun launches(intent: Intent) = main.own(LaunchIntentsViewModel(SavedStateHandle(), context, intentResults(context))).also { it.launched(intent) }

    /** The screens of a fresh start by [intent]. */
    private suspend fun startsWith(intent: Intent = icon): List<NavKey>? =
        startScreens(needsOnboarding = false, launches(intent).fromIcon, StartChat(lastChat().toStartIn()))

    private val home = listOf<NavKey>(ConversationsRoute)

    private fun homeAnd(id: String) = listOf(ConversationsRoute, ChatRoute(id))

    @Test
    fun `off by default, Locus starts on home`() = runBlocking {
        lastChat().opened(chat())
        assertEquals(home, startsWith())
    }

    @Test
    fun `on, the icon and Recents start in the chat open last, over home`() = runBlocking {
        setting(true)
        assertEquals(home, startsWith(), "no chat was open yet")
        lastChat().opened(chat())
        val second = chat().also { lastChat().opened(it) }
        assertEquals(homeAnd(second), startsWith())
        assertEquals(homeAnd(second), startsWith(Intent(LaunchActions.NEW_CHAT).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)))
    }

    @Test
    fun `a deleted chat, and one locked since, start on home`() = runBlocking {
        setting(true)
        val id = chat().also { lastChat().opened(it) }
        lock.setChatLocked(id, true)
        assertEquals(home, startsWith())
        lock.setChatLocked(id, false)
        assertEquals(homeAnd(id), startsWith())
        graph.conversations.delete(id)
        assertEquals(home, startsWith())
    }

    @Test
    fun `with Lock Locus on, the chat is decided at the unlock, so one deleted meanwhile starts on home`() = runBlocking {
        setting(true)
        lock.setEnabled(true)
        val locked = AppLock.forTest(graph.settingsRepository, device = { true }, scope = scope)
        locked.status.first { it?.appLocked == true }
        val id = chat().also { lastChat().opened(it) }
        val vm = main.own(StartChatViewModel(LastChat(context, graph.settingsRepository, graph.conversations, locked, Dispatchers.IO), graph.settingsRepository))
        assertNull(withTimeoutOrNull(300) { vm.start.filterNotNull().first() }, "decided before the unlock")
        graph.conversations.delete(id)
        locked.unlocked()
        assertEquals(StartChat(null), withTimeout(10_000) { vm.start.filterNotNull().first() })
    }

    @Test
    fun `temporary and locked chats aren't remembered, the one before them stays`() = runBlocking {
        setting(true)
        val id = chat().also { lastChat().opened(it) }
        lastChat().opened(chat(temporary = true))
        lastChat().opened(chat().also { lock.setChatLocked(it, true) })
        lastChat().opened("no-such-chat")
        assertEquals(homeAnd(id), startsWith())
    }

    @Test
    fun `a coding agent's chat counts, also one that was a Locus chat when it was opened`() = runBlocking {
        setting(true)
        lastChat().opened(chat())
        val agent = chat().also { adopt(it) }
        lastChat().opened(agent)
        assertEquals(homeAnd(agent), startsWith())
        val picked = chat().also { lastChat().opened(it) }
        adopt(picked)
        assertEquals(homeAnd(picked), startsWith())
        lock.setChatLocked(picked, true)
        assertEquals(home, startsWith())
    }

    private suspend fun adopt(id: String) = assertEquals(
        ConversationRepository.Adoption.ADOPTED,
        graph.conversations.adoptForAgent(id) { ExternalAgentChatEntity(id, "codex-acp", null, "", null, ExternalTranscript().encode(), 1L, 1L) },
    )

    @Test
    fun `whatever else opens Locus wins`() = runBlocking {
        setting(true)
        lastChat().opened(chat())
        val main = Intent(context, MainActivity::class.java)
        val ways = LaunchActions.ALL.associateWith { Intent(main).setAction(it) } + mapOf(
            "a share" to Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "hi"),
            "shared files" to Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/png"),
            "selected text" to Intent(Intent.ACTION_PROCESS_TEXT),
            "the assist gesture" to Intent(Intent.ACTION_ASSIST),
            "a chat's shortcut" to OpenChatLink.attach(context, Intent(Intent.ACTION_VIEW), "c9"),
            "a chat's notification" to OpenChatLink.attach(context, icon, "c9"),
            "a notification without a chat" to OpenChatLink.markHome(icon),
            "a plain start by a widget" to main,
        )
        for ((name, intent) in ways) assertEquals(home, startsWith(intent), name)
    }

    @Test
    fun `a notification tapped while the lock screen is in front wins too, another tap on the icon doesn't`() = runBlocking {
        val state = SavedStateHandle()
        val launches = main.own(LaunchIntentsViewModel(state, context, intentResults(context)))
        launches.launched(icon)
        launches.reopened(icon)
        assertTrue(launches.fromIcon)
        // Rotated on the lock screen: still a start from the icon.
        assertTrue(main.own(LaunchIntentsViewModel(state, context, intentResults(context))).fromIcon)
        launches.reopened(OpenChatLink.attach(context, icon, "c9"))
        assertEquals(false, launches.fromIcon)
    }

    @Test
    fun `setup comes first, and nothing shows until the last chat is known`() {
        val chat = StartChat("c1")
        assertNull(startScreens(needsOnboarding = null, fromIcon = true, chat = chat))
        assertEquals(listOf<NavKey>(OnboardingRoute), startScreens(needsOnboarding = true, fromIcon = true, chat = chat))
        assertNull(startScreens(needsOnboarding = false, fromIcon = true, chat = null))
        assertEquals(home, startScreens(needsOnboarding = false, fromIcon = false, chat = null))
    }

    @Test
    fun `turning it on remembers the chat that is open, turning it off forgets it`(): Unit = runBlocking {
        val id = chat()
        val vm = main.own(StartChatViewModel(lastChat(), graph.settingsRepository))
        assertEquals(StartChat(null), withTimeout(10_000) { vm.start.filterNotNull().first() })
        vm.chatOpen(id)
        setting(true)
        until(id)
        // Home on top: the last chat stays the last.
        vm.chatOpen(null)
        assertEquals(id, lastChat().toStartIn())
        setting(false)
        until(null)
    }

    /** Waits for the kept id itself, whatever the setting says. */
    private suspend fun until(id: String?) = withTimeout(10_000) {
        while (context.getSharedPreferences("last_chat", Context.MODE_PRIVATE).getString("chat", null) != id) kotlinx.coroutines.delay(10)
    }
}
