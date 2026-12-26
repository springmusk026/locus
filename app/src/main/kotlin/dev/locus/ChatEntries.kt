package dev.locus

import androidx.navigation3.runtime.NavKey

/*
 * One screen per chat on the back stack (docs/design/unified-agent-chats.md, "One screen per chat"): two entries of a chat
 * share its draft and would write over each other. [AppNavigation.openChat] is the one way to an existing chat.
 */

/** The chat this entry shows, by either route; null for every other screen. */
internal val NavKey.chatId: String? get() = (this as? ChatRoute)?.conversationId ?: (this as? ExternalChatRoute)?.chatId

/**
 * What a chat's entry keeps its state and view models under: the chat, not the whole route, so a chat that is open
 * keeps its screen (text, voice mode, an edit) when it's asked to jump to a message.
 */
internal fun chatContentKey(chatId: String): String = "chat:$chatId"

/** Opens the chat itself: no message to jump to and no draft. */
internal fun AppNavigation.openChat(backStack: MutableList<NavKey>, conversationId: String) = openChat(backStack, ChatRoute(conversationId))

/** This entry of an open chat, asked to jump to message [messageId]; asked again for the same one, it jumps again. */
internal fun NavKey.focusedOn(chatId: String, messageId: String): ChatRoute {
    val open = this as? ChatRoute ?: ChatRoute(chatId)
    return open.copy(focusMessageId = messageId, focusAsk = open.focusAsk + 1)
}

/**
 * Takes the entry at [index] out. Where that leaves the same screen twice in a row (a project, its chat, the project
 * again) one goes too: both share one state, and Back from one to the other would seem to do nothing.
 */
internal fun MutableList<NavKey>.takeOut(index: Int): NavKey {
    val taken = removeAt(index)
    if (index in 1..lastIndex && this[index - 1] == this[index] && this[index].chatId == null) removeAt(index)
    return taken
}

/** A back stack saved before chats had one screen each: of a chat open more than once, the screen nearest the top stays. */
internal fun MutableList<NavKey>.keepOneScreenPerChat() {
    val seen = mutableSetOf<String>()
    for (index in indices.reversed()) {
        // Taking one out may take its neighbour above too, never one not looked at yet.
        val chat = getOrNull(index)?.chatId ?: continue
        if (!seen.add(chat)) takeOut(index)
    }
}
