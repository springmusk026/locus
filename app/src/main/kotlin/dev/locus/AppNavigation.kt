package dev.locus

import androidx.navigation3.runtime.NavKey
import dev.locus.core.model.SettingsDestination

/**
 * The back-stack moves MainActivity makes for Locus's ways in (docs/design/android-bridge.md): a
 * launcher shortcut, the tile, the assist gesture, a widget, a notification and a "Settings → …" link.
 * Kept out of the composable so app/src/test can check them on a plain list.
 */
internal object AppNavigation {
    /**
     * Home alone: everything above it goes, and home replaces the bottom entry when that isn't home (setup). With
     * [twoPane] (home and its chat side by side), the chat open right above home stays beside it; only what's over them goes.
     */
    fun home(backStack: MutableList<NavKey>, twoPane: Boolean = false) {
        val beside = twoPane && backStack.firstOrNull() == ConversationsRoute && backStack.getOrNull(1) is ChatRoute
        val keep = if (beside) 2 else 1
        while (backStack.size > keep) backStack.removeAt(backStack.lastIndex)
        if (backStack.firstOrNull() != ConversationsRoute) {
            backStack.add(0, ConversationsRoute)
            while (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
        }
    }

    /** Opens [route] unless it is already on top, so a second tap doesn't stack the same screen twice. */
    fun openOnce(backStack: MutableList<NavKey>, route: NavKey) {
        if (backStack.lastOrNull() != route) backStack.add(route)
    }

    /**
     * A chat picked on home. Beside home's list at expanded width ([twoPane]) it takes the place of another chat open
     * there, so picking one chat after another doesn't pile them up behind back; elsewhere it opens on top
     * (docs/design/adaptive-layout.md). A chat already open comes up as from anywhere else ([openChat]).
     */
    fun openFromHome(backStack: MutableList<NavKey>, chat: ChatRoute, twoPane: Boolean) {
        val open = backStack.lastOrNull()?.chatId
        val besideHome = open != null && backStack.getOrNull(backStack.lastIndex - 1) == ConversationsRoute
        if (twoPane && besideHome && open != chat.conversationId) backStack.removeAt(backStack.lastIndex)
        openChat(backStack, chat)
    }

    /**
     * Chats deleted on home: the one open beside home, if it's one of them, closes, so the chat pane goes back to
     * "Pick a chat" rather than saying the chat is gone (docs/design/adaptive-layout.md). Nothing else moves.
     */
    fun closeDeleted(backStack: MutableList<NavKey>, ids: Set<String>) {
        val open = backStack.lastOrNull() as? ChatRoute
        if (open != null && open.conversationId in ids && backStack.getOrNull(backStack.lastIndex - 1) == ConversationsRoute) {
            backStack.removeAt(backStack.lastIndex)
        }
    }

    /**
     * What closes [conversationId]'s chat from inside it: its delete, the Back of a chat that's gone, declining its
     * unlock beside home. It goes as back does only while it's the top entry; once another chat took its place
     * beside home, another screen opened over it or it closed already, nothing moves, and the app never closes.
     */
    fun closeChat(backStack: MutableList<NavKey>, conversationId: String, finish: () -> Unit) {
        if (backStack.lastOrNull()?.chatId == conversationId) back(backStack, finish)
    }

    /**
     * The one way to a chat that may be open already, from inside the app or out: on top. One open further down moves up
     * with its screen, so there's one box for it, and the screens above it stay behind it, with what the user was
     * writing there: Back goes to them. An open chat jumps to [chat]'s message when it names one, and [handDraft]
     * gets [chat]'s draft for its box, to go after what the user has there; it doesn't start voice mode.
     */
    fun openChat(backStack: MutableList<NavKey>, chat: ChatRoute, handDraft: (chatId: String, draft: String) -> Unit = { _, _ -> }) {
        val id = chat.conversationId
        val at = backStack.indexOfLast { it.chatId == id }
        if (at < 0) {
            backStack.add(chat)
            return
        }
        chat.draft?.let { handDraft(id, it) }
        val entry = chat.focusMessageId?.let { backStack[at].focusedOn(id, it) } ?: backStack[at]
        if (at == backStack.lastIndex) {
            if (backStack[at] != entry) backStack[at] = entry
        } else {
            backStack.takeOut(at)
            backStack.add(entry)
        }
    }

    /**
     * The chat a draft was moved to, or Undo's way back to the one it came from (docs/design/move-draft.md). When it's
     * open further down, the chat left for it closes: it handed its draft over, and Undo may delete it. The screens
     * between them stay ([openChat]).
     */
    fun returnToChat(backStack: MutableList<NavKey>, conversationId: String) {
        val open = backStack.indexOfLast { it.chatId == conversationId }
        if (open in 0 until backStack.lastIndex && backStack.last().chatId != null) backStack.removeAt(backStack.lastIndex)
        openChat(backStack, conversationId)
    }

    /**
     * Tasks from a chat's "Repeat as a task" or a task_draft card (docs/design/scheduled-runs.md, "From a chat"): on top,
     * or back to it when it's open further down (a run's chat opened from Tasks), so one Tasks screen takes the hand-off.
     */
    fun openTasks(backStack: MutableList<NavKey>) {
        val open = backStack.lastIndexOf(TasksRoute)
        if (open < 0) {
            backStack.add(TasksRoute)
            return
        }
        while (backStack.size > open + 1) backStack.removeAt(backStack.lastIndex)
    }

    /**
     * What a [LaunchActions] action opens. [newChat] creates a chat and returns its id once it exists, or null (it
     * needs the data layer); [focusAsk] asks home's ask bar to take focus. They only open screens.
     * [twoPane]: home and its chat show side by side, so going home keeps that chat ([home]). [onScreen] runs the new
     * chat's opening when [backStack] is the screen's ([AppIntents.handle]).
     */
    suspend fun launch(
        backStack: MutableList<NavKey>,
        action: String,
        newChat: suspend () -> String?,
        focusAsk: () -> Unit,
        twoPane: Boolean = false,
        onScreen: suspend (open: () -> Unit) -> Unit = { it() },
    ) {
        when (action) {
            // One screen of it, even when a replay asks again (AppIntents.handle).
            LaunchActions.NEW_CHAT -> newChat()?.let { id -> onScreen { openChat(backStack, id) } }
            // Voice mode in a new chat (docs/design/voice-mode.md).
            LaunchActions.VOICE -> newChat()?.let { id -> onScreen { openChat(backStack, ChatRoute(id, voice = true)) } }
            LaunchActions.ASK -> {
                home(backStack, twoPane)
                focusAsk()
            }
            // Needs you is on home: back to it, without the ask bar's keyboard.
            LaunchActions.NEEDS_YOU -> home(backStack, twoPane)
            LaunchActions.WORKSPACE -> openOnce(backStack, WorkspaceRoute())
            LaunchActions.INSIGHTS -> openOnce(backStack, AnalyticsRoute)
            LaunchActions.USAGE_LIMITS -> openOnce(backStack, UsageLimitsRoute())
            LaunchActions.UPDATES -> openOnce(backStack, SettingsRoute(SettingsDestination.About))
            LaunchActions.MODELS -> openOnce(backStack, SettingsRoute(SettingsDestination.Models))
        }
    }

    /** Where a "Settings → …" link goes: On-device models is a screen of its own, not a page inside Settings. */
    fun settingsLink(page: SettingsDestination): NavKey =
        if (page == SettingsDestination.OnDeviceModels) OnDeviceModelsRoute else SettingsRoute(page)

    /** Back. Never empties the back stack (NavDisplay requires an entry): leaving home calls [finish], which closes the app. */
    fun back(backStack: MutableList<NavKey>, finish: () -> Unit) {
        if (backStack.size > 1) backStack.removeAt(backStack.lastIndex) else finish()
    }
}
