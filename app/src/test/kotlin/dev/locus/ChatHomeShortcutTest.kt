package dev.locus

import android.app.Application
import android.content.Context
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.agent.OpenChatLink
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.shortcuts.ChatShortcuts
import dev.locus.core.data.shortcuts.PinRequest
import dev.locus.core.model.Conversation
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * "Add to home screen" (docs/design/android-bridge.md): the launcher is asked for the chat's own shortcut id, a label
 * that never names a locked chat, and the chat's OpenChatLink.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ChatHomeShortcutTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val graph = TestGraph(scope)
    private val lock = AppLock.forTest(graph.settingsRepository, device = { true }, scope = scope)
    private val shortcuts = ChatShortcuts(context, graph.conversations, scope, lock)

    @After
    fun stop() = scope.cancel()

    private suspend fun chat(title: String): Conversation =
        graph.conversations.create(null).also { graph.conversations.rename(it.id, title) }

    /**
     * What the launcher pinned. Robolectric's ShortcutManager keeps requested pins apart without marking them pinned,
     * so getShortcuts(FLAG_MATCH_PINNED) doesn't list them there, and its updateShortcuts files them as dynamic: what
     * the sync does to them afterwards is decided by PinnedChatSync, tested on the JVM (core/data).
     */
    private fun pinned(): List<ShortcutInfo> = context.getSystemService(ShortcutManager::class.java).pinnedShortcuts

    @Test
    fun `the launcher is asked for the chat's shortcut, named and opening that chat`() = runBlocking {
        val c = chat("Trip to Lisbon")
        assertEquals(PinRequest.ASKED, shortcuts.requestPin(c.id))
        val shortcut = pinned().single()
        // The dynamic shortcut's id, so the two are one shortcut.
        assertEquals("chat:${c.id}", shortcut.id)
        assertEquals("Trip to Lisbon", shortcut.shortLabel.toString())
        assertEquals("Trip to Lisbon", shortcut.longLabel.toString())
        // Opens through MainActivity's checked link, so the app lock and the chat's lock still ask.
        assertEquals(c.id, OpenChatLink.chatId(context, checkNotNull(shortcut.intent)))
    }

    @Test
    fun `a locked chat, and any chat with Lock Locus on, goes on the home screen as Locus chat`() = runBlocking {
        val secret = chat("Secret plans")
        lock.setChatLocked(secret.id, true)
        assertEquals(PinRequest.ASKED, shortcuts.requestPin(secret.id))
        assertEquals("Locus chat", pinned().single { it.id == "chat:${secret.id}" }.shortLabel.toString())
        lock.setChatLocked(secret.id, false)
        lock.setEnabled(true)
        val other = chat("Groceries")
        assertEquals(PinRequest.ASKED, shortcuts.requestPin(other.id))
        assertEquals("Locus chat", pinned().single { it.id == "chat:${other.id}" }.shortLabel.toString())
    }

    @Test
    fun `nothing is asked where the launcher can't, or for a chat that can't be a shortcut`() = runBlocking {
        val manager = context.getSystemService(ShortcutManager::class.java)
        // A scheduled run's chat, like a helper or an imported archive, is never a shortcut.
        assertEquals(PinRequest.NOT_OFFERED, shortcuts.requestPin(chat("Scheduled: digest · 1/1").id))
        assertEquals(PinRequest.NOT_OFFERED, shortcuts.requestPin("no-such-chat"))
        shadowOf(manager).setIsRequestPinShortcutSupported(false)
        assertEquals(PinRequest.UNSUPPORTED, shortcuts.requestPin(chat("Trip").id))
        assertTrue(pinned().isEmpty())
    }
}
