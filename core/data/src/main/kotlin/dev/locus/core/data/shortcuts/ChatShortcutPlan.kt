package dev.locus.core.data.shortcuts

import dev.locus.core.model.AppLockSettings
import dev.locus.core.model.Conversation
import dev.locus.core.model.ImportedChats

/**
 * One chat as a launcher shortcut, and a Direct Share target when [shareable]: an external agent's chat isn't
 * one (a share lands in Locus's composer as a draft; docs/design/unified-agent-chats.md).
 */
data class ChatShortcut(val id: String, val conversationId: String, val title: String, val pinned: Boolean, val rank: Int, val shareable: Boolean = true)

/**
 * Which chats become shortcuts (docs/design/android-bridge.md): pinned chats first, then the most
 * recent, at most [max]; never helpers, temporary chats or scheduled runs. External-agent chats are shortcuts
 * (opened through the chat route's gate) but not share targets. Pure, so it is tested on the JVM.
 */
object ChatShortcutPlan {
    /** Most launchers show four shortcuts in an app's menu, and the static ones take three. */
    const val DEFAULT_MAX = 4

    const val PREFIX = "chat:"

    /** The share-target category in res/xml/shortcuts.xml (app). */
    const val SHARE_CATEGORY = "dev.locus.category.SHARE_TO_CHAT"

    fun idOf(conversationId: String) = PREFIX + conversationId

    /** The chat a shortcut id (from a share's EXTRA_SHORTCUT_ID) names, or null for any other id. */
    fun chatOf(shortcutId: String?): String? = shortcutId?.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)?.takeIf { it.isNotBlank() }

    /**
     * [lock]: with Lock Locus on there are no chat shortcuts (the launcher and the share sheet would show
     * chat titles to anyone holding the phone), and a locked chat is never one (docs/design/app-lock.md).
     */
    fun plan(chats: List<Conversation>, max: Int = DEFAULT_MAX, lock: AppLockSettings = AppLockSettings()): List<ChatShortcut> {
        if (max <= 0 || lock.enabled) return emptyList()
        val eligible = chats.filter { c -> pinnable(c) && c.id !in lock.lockedChats }
        val (pinned, rest) = eligible.partition { it.pinned }
        return (pinned.sortedByDescending { it.updatedAt } + rest.sortedByDescending { it.updatedAt })
            .take(max)
            .mapIndexed { rank, c -> ChatShortcut(idOf(c.id), c.id, title(c), c.pinned, rank, shareable = !c.external) }
    }

    /**
     * Whether [chat] can be a shortcut at all: on the home screen ("Add to home screen") or among the dynamic
     * ones, lock aside (a lock only changes the label, [label]). Never a helper, a temporary chat or a scheduled
     * run; an imported archive is read-only, so a shortcut into one would have nowhere to type.
     */
    fun pinnable(chat: Conversation): Boolean = usersOwn(chat) && !chat.title.startsWith("Scheduled: ") && !ImportedChats.isImported(chat.id)

    /**
     * What [chat]'s shortcut says on the launcher: its title, or [generic] ("Locus chat") for a locked chat,
     * a hidden one, and every chat while Lock Locus is on, so the home screen never names a chat the lock keeps
     * private (docs/design/app-lock.md). An agent's chat is stored hidden but listed, so it keeps its title.
     */
    fun label(chat: Conversation, lock: AppLockSettings, generic: String): String = when {
        lock.enabled || chat.id in lock.lockedChats -> generic
        chat.hidden && !chat.external -> generic
        else -> title(chat)
    }

    /** [label] for every [pinnable] chat in [chats], by chat id: what a pinned shortcut to each should say now. */
    fun labels(chats: List<Conversation>, lock: AppLockSettings, generic: String): Map<String, String> =
        chats.filter(::pinnable).associate { it.id to label(it, lock, generic) }

    /**
     * The chat a share's EXTRA_SHORTCUT_ID names, only when that chat is one of Locus's Direct Share
     * targets right now ([plan]); null otherwise. Any app can put any shortcut id on a share, and Android
     * doesn't say who sent it (the share sheet starts Locus on the sharing app's behalf), so an id is
     * trusted only as far as it names a target the share sheet could have offered: never a locked,
     * hidden, imported, helper, external-agent or older chat, and nothing with Lock Locus on.
     */
    fun shareTarget(shortcutId: String?, plan: List<ChatShortcut>): String? =
        chatOf(shortcutId)?.takeIf { id -> plan.any { it.conversationId == id && it.shareable } }

    /** Ids published before and no longer in [now]: removed, long-lived copies included, so a deleted chat leaves no shortcut. */
    fun removed(before: Set<String>, now: List<ChatShortcut>): Set<String> = before.filter { it.startsWith(PREFIX) }.toSet() - now.map { it.id }.toSet()

    /** A chat in the user's list: neither a helper nor a temporary chat (an agent's chat is stored hidden but listed). */
    private fun usersOwn(chat: Conversation): Boolean = (!chat.hidden || chat.external) && chat.parentConversationId == null

    /** Bounded and never empty. */
    private fun title(chat: Conversation): String = chat.title.ifBlank { "Chat" }.take(MAX_LABEL)

    private const val MAX_LABEL = 40
}
