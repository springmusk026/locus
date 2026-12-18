package dev.locus.core.data.shortcuts

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutManagerCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.R
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/** How asking the launcher to put a chat on the home screen went ([ChatShortcuts.requestPin]). */
enum class PinRequest {
    /** The launcher shows its own dialog, which confirms. */
    ASKED,

    /** This launcher can't take shortcuts. */
    UNSUPPORTED,

    /** Not a chat that can be a shortcut ([ChatShortcutPlan.pinnable]), or it's gone. */
    NOT_OFFERED,

    /** The launcher refused, or Android threw. */
    FAILED,
}

/**
 * Keeps the launcher's chat shortcuts in step with the chat list: dynamic shortcuts for pinned and
 * recent chats, each also a Direct Share target (sharing to one lands in that chat), long-lived so the
 * share sheet can rank them; and the chats the user put on the home screen ([requestPin]), whose labels
 * follow the locks and which are disabled once their chat is deleted. Started once from the app's startup.
 */
@Singleton
class ChatShortcuts @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val conversations: ConversationRepository,
    @param:ApplicationScope private val scope: CoroutineScope,
    private val appLock: AppLock,
) {
    @Volatile private var published: Set<String> = emptySet()

    @Volatile private var publishedPlan: List<ChatShortcut>? = null

    /** The dynamic shortcuts and what each chat on the home screen should say, as one change. */
    private data class Wanted(val plan: List<ChatShortcut>, val labels: Map<String, String>)

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    fun start() {
        scope.launch {
            val max = maxChats()
            val generic = context.getString(R.string.data_shortcut_chat_generic)
            // Waits for the lock's settings, so a locked chat is never published while they load.
            // The user's listed chats, agent chats included (docs/design/unified-agent-chats.md).
            combine(conversations.listed, appLock.status.filterNotNull()) { chats, lock ->
                Wanted(ChatShortcutPlan.plan(chats, max, lock.settings), ChatShortcutPlan.labels(chats, lock.settings, generic))
            }
                .distinctUntilChanged()
                .debounce(1_000)
                .collectLatest { wanted ->
                    // Rate-limited or refused by the launcher: the next change tries again.
                    tryOnce { if (wanted.plan != publishedPlan) publish(wanted.plan) }
                    // After publishing: a pinned shortcut sharing a dynamic one's id has just taken its label. Android
                    // refuses updates while Locus is rate-limited in the background, and a title must not stay on the
                    // home screen until the next change, so a refused sync is tried again (a newer change replaces it).
                    var wait = SYNC_RETRY_MS
                    while (!trySync { syncPinned(wanted.labels, generic) }) {
                        delay(wait)
                        wait = (wait * 2).coerceAtMost(SYNC_RETRY_MAX_MS)
                    }
                }
        }
    }

    /**
     * The chat a share to Locus lands in from Direct Share ([ChatShortcutPlan.shareTarget]): checked
     * against the plan as it stands now, not the last one published, so a share that starts Locus works
     * before the first publish.
     */
    suspend fun shareTarget(shortcutId: String?): String? {
        if (ChatShortcutPlan.chatOf(shortcutId) == null) return null
        val lock = appLock.status.filterNotNull().first().settings
        return ChatShortcutPlan.shareTarget(shortcutId, ChatShortcutPlan.plan(conversations.listed.first(), maxChats(), lock))
    }

    /** Whether the launcher takes shortcuts on the home screen ("Add to home screen"). */
    fun canPin(): Boolean = runCatching { ShortcutManagerCompat.isRequestPinShortcutSupported(context) }.getOrDefault(false)

    /**
     * Asks the launcher to put [conversationId] on the home screen, under the dynamic shortcut's id so the two are one
     * shortcut, labelled by [ChatShortcutPlan.label]: a locked chat, or any chat with Lock Locus on, is "Locus chat".
     * The shortcut opens the chat as a notification does, through the app lock and the chat's lock.
     */
    suspend fun requestPin(conversationId: String): PinRequest {
        val chat = conversations.get(conversationId)?.takeIf(ChatShortcutPlan::pinnable)
        val launch = chatShortcutLaunch(context)
        return when {
            !canPin() -> PinRequest.UNSUPPORTED
            chat == null -> PinRequest.NOT_OFFERED
            launch == null -> PinRequest.FAILED
            ask(chat, launch) -> PinRequest.ASKED
            else -> PinRequest.FAILED
        }
    }

    /** The launcher's own dialog for [chat]; false if it refused. */
    private suspend fun ask(chat: Conversation, launch: Intent): Boolean {
        // Read from the store: the status flow can lag a lock set just before.
        val lock = appLock.storedSettings()
        val label = ChatShortcutPlan.label(chat, lock, context.getString(R.string.data_shortcut_chat_generic))
        val info = chatShortcutBuilder(context, launch, ChatShortcutPlan.idOf(chat.id), chat.id, label).setIcon(chatShortcutIcon(context, chat.pinned)).build()
        return try {
            ShortcutManagerCompat.requestPinShortcut(context, info, null)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // IllegalStateException while Locus isn't in the foreground, or the launcher's process failing.
            false
        }
    }

    private fun maxChats(): Int =
        runCatching { ShortcutManagerCompat.getMaxShortcutCountPerActivity(context) }.getOrDefault(ChatShortcutPlan.DEFAULT_MAX)
            .let { (it - STATIC_COUNT).coerceIn(0, ChatShortcutPlan.DEFAULT_MAX) }

    private fun publish(plan: List<ChatShortcut>) {
        val gone = ChatShortcutPlan.removed(published + ShortcutManagerCompat.getDynamicShortcuts(context).map { it.id }, plan)
        // Dynamic and cached copies only: a shortcut on the home screen stays, and syncPinned keeps it right.
        if (gone.isNotEmpty()) ShortcutManagerCompat.removeLongLivedShortcuts(context, gone.toList())
        val launch = chatShortcutLaunch(context) ?: return
        val shortcuts = plan.map { s ->
            chatShortcutBuilder(context, launch, s.id, s.conversationId, s.title)
                .setIcon(chatShortcutIcon(context, s.pinned))
                .setRank(s.rank)
                .setLongLived(true)
                .apply { if (s.shareable) setCategories(setOf(ChatShortcutPlan.SHARE_CATEGORY)) }
                .build()
        }
        ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
        published = plan.map { it.id }.toSet()
        publishedPlan = plan
    }

    /**
     * Applies [PinnedChatSync] to the chats on the home screen. [labels]: by chat id, [ChatShortcutPlan.labels].
     * False when Android refused an update (rate-limited), to be tried again.
     */
    private suspend fun syncPinned(labels: Map<String, String>, generic: String): Boolean {
        val changes = pinnedChanges(labels, generic)
        val launch = chatShortcutLaunch(context)
        if (changes.isEmpty || launch == null) return true
        fun infos(labelled: Map<String, String>) = labelled.mapNotNull { (id, label) ->
            ChatShortcutPlan.chatOf(id)?.let { chat -> chatShortcutBuilder(context, launch, id, chat, label).build() }
        }
        if (changes.enable.isNotEmpty()) ShortcutManagerCompat.enableShortcuts(context, infos(changes.enable.associateWith { changes.relabel[it] ?: generic }))
        val updated = changes.relabel.isEmpty() || ShortcutManagerCompat.updateShortcuts(context, infos(changes.relabel))
        if (changes.disable.isNotEmpty()) ShortcutManagerCompat.disableShortcuts(context, changes.disable, context.getString(R.string.data_shortcut_chat_deleted))
        return updated
    }

    private suspend fun pinnedChanges(labels: Map<String, String>, generic: String): PinnedChatSync.Changes {
        val pinned = ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED)
            .filter { ChatShortcutPlan.chatOf(it.id) != null }
            .map { PinnedShortcut(it.id, it.shortLabel.toString(), it.isEnabled) }
        if (pinned.isEmpty()) return PinnedChatSync.Changes()
        // Not among the listed chats: deleted, unless the database still has it.
        val gone = pinned.mapNotNull { ChatShortcutPlan.chatOf(it.id) }.filter { it !in labels && conversations.get(it) == null }.toSet()
        return PinnedChatSync.decide(pinned, labels, gone, generic)
    }

    private inline fun tryOnce(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Left for the next change.
        }
    }

    /** [block]'s result; false when it threw, so it is tried again. */
    private inline fun trySync(block: () -> Boolean): Boolean = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    private companion object {
        /** First wait before a refused pinned-shortcut update is tried again; doubles up to [SYNC_RETRY_MAX_MS]. */
        const val SYNC_RETRY_MS = 5_000L
        const val SYNC_RETRY_MAX_MS = 300_000L

        /** New chat, Voice and Workspace (res/xml/shortcuts.xml). */
        const val STATIC_COUNT = 3
    }
}
