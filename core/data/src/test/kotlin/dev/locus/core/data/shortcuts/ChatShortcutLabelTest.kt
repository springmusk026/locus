package dev.locus.core.data.shortcuts

import dev.locus.core.model.AppLockSettings
import dev.locus.core.model.ChatImportSource
import dev.locus.core.model.Conversation
import dev.locus.core.model.ImportedChats
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which chats may go on the home screen, and what their shortcut says there (docs/design/android-bridge.md). */
class ChatShortcutLabelTest {
    private fun chat(id: String, title: String = "Trip to Lisbon", hidden: Boolean = false, parent: String? = null) =
        Conversation(id, title, null, "s", 0, 1, parentConversationId = parent, hidden = hidden)

    private val generic = "Locus chat"

    @Test
    fun `a chat's shortcut says its title`() {
        assertEquals("Trip to Lisbon", ChatShortcutPlan.label(chat("a"), AppLockSettings(), generic))
        // Bounded and never empty, as the dynamic shortcuts are, so the two never fight over one id.
        assertEquals("x".repeat(40), ChatShortcutPlan.label(chat("a", title = "x".repeat(100)), AppLockSettings(), generic))
        assertEquals("Chat", ChatShortcutPlan.label(chat("a", title = " "), AppLockSettings(), generic))
    }

    @Test
    fun `a locked chat, a hidden one and any chat with Lock Locus on never show their title`() {
        assertEquals(generic, ChatShortcutPlan.label(chat("a"), AppLockSettings(lockedChats = setOf("a")), generic))
        assertEquals(generic, ChatShortcutPlan.label(chat("a"), AppLockSettings(enabled = true), generic))
        assertEquals(generic, ChatShortcutPlan.label(chat("a", hidden = true), AppLockSettings(), generic))
        // Another chat's lock doesn't matter.
        assertEquals("Trip to Lisbon", ChatShortcutPlan.label(chat("a"), AppLockSettings(lockedChats = setOf("b")), generic))
    }

    @Test
    fun `an agent chat is stored hidden but listed, so it keeps its title`() {
        val agent = chat("agent", title = "Fix the build", hidden = true).copy(agentType = Conversation.EXTERNAL_AGENT)
        assertEquals("Fix the build", ChatShortcutPlan.label(agent, AppLockSettings(), generic))
        assertEquals(generic, ChatShortcutPlan.label(agent, AppLockSettings(lockedChats = setOf("agent")), generic))
    }

    @Test
    fun `the chats the dynamic shortcuts take can go on the home screen, locked or not`() {
        assertTrue(ChatShortcutPlan.pinnable(chat("a")))
        assertTrue(ChatShortcutPlan.pinnable(chat("agent", hidden = true).copy(agentType = Conversation.EXTERNAL_AGENT)))
        assertFalse(ChatShortcutPlan.pinnable(chat("tmp", hidden = true)), "a temporary chat")
        assertFalse(ChatShortcutPlan.pinnable(chat("h", parent = "a")), "a helper")
        assertFalse(ChatShortcutPlan.pinnable(chat("s", title = "Scheduled: digest · 1/1")), "a scheduled run")
        assertFalse(ChatShortcutPlan.pinnable(chat(ImportedChats.chatId(ChatImportSource.entries.first(), "x"))), "an imported archive")
    }

    @Test
    fun `every chat that can be pinned has its label, locked ones the generic one`() {
        val chats = listOf(chat("a", title = "Open"), chat("b", title = "Secret"), chat("h", parent = "a"), chat("tmp", hidden = true))
        val labels = ChatShortcutPlan.labels(chats, AppLockSettings(lockedChats = setOf("b")), generic)
        assertEquals(mapOf("a" to "Open", "b" to generic), labels)
        assertEquals(mapOf("a" to generic, "b" to generic), ChatShortcutPlan.labels(chats, AppLockSettings(enabled = true), generic))
    }
}
