package dev.locus.core.data.shortcuts

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What ChatShortcuts does to the chats the user put on the home screen as the chats change (docs/design/android-bridge.md). */
class PinnedChatSyncTest {
    private val generic = "Locus chat"

    private fun pinned(chat: String, label: String, enabled: Boolean = true) = PinnedShortcut(ChatShortcutPlan.idOf(chat), label, enabled)

    @Test
    fun `nothing changes while every label is right`() {
        val sync = PinnedChatSync.decide(listOf(pinned("a", "Trip"), pinned("b", generic)), labels = mapOf("a" to "Trip", "b" to generic), gone = emptySet(), generic)
        assertEquals(PinnedChatSync.Changes(), sync)
        assertTrue(sync.isEmpty)
    }

    @Test
    fun `a chat that was locked, hidden or renamed gets its label now`() {
        val sync = PinnedChatSync.decide(
            listOf(pinned("locked", "Secret plans"), pinned("renamed", "Old name")),
            labels = mapOf("locked" to generic, "renamed" to "New name"),
            gone = emptySet(),
            generic,
        )
        assertEquals(mapOf("chat:locked" to generic, "chat:renamed" to "New name"), sync.relabel)
        assertTrue(sync.disable.isEmpty())
    }

    @Test
    fun `a chat that still exists but can't be named here is generic`() {
        // Not among the labelled chats (no longer listed) and not deleted.
        val sync = PinnedChatSync.decide(listOf(pinned("x", "Its title")), labels = emptyMap(), gone = emptySet(), generic)
        assertEquals(mapOf("chat:x" to generic), sync.relabel)
    }

    @Test
    fun `a deleted chat's shortcut loses its title and is disabled, once`() {
        val sync = PinnedChatSync.decide(listOf(pinned("gone", "Its title"), pinned("lockedGone", generic)), labels = emptyMap(), gone = setOf("gone", "lockedGone"), generic)
        assertEquals(mapOf("chat:gone" to generic), sync.relabel)
        assertEquals(listOf("chat:gone", "chat:lockedGone"), sync.disable)
        // Already disabled: left alone.
        val again = PinnedChatSync.decide(listOf(pinned("gone", generic, enabled = false)), labels = emptyMap(), gone = setOf("gone"), generic)
        assertTrue(again.isEmpty)
    }

    @Test
    fun `a disabled shortcut whose chat is back (a restore) works again, under its right label`() {
        val sync = PinnedChatSync.decide(listOf(pinned("back", generic, enabled = false)), labels = mapOf("back" to "Its title"), gone = emptySet(), generic)
        assertEquals(listOf("chat:back"), sync.enable)
        assertEquals(mapOf("chat:back" to "Its title"), sync.relabel)
    }

    @Test
    fun `other pinned shortcuts are never touched`() {
        val sync = PinnedChatSync.decide(listOf(PinnedShortcut("new_chat", "New chat", true)), labels = emptyMap(), gone = emptySet(), generic)
        assertTrue(sync.isEmpty)
    }
}
