package dev.locus

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.snapshotFlow
import androidx.navigation3.runtime.NavKey
import dev.locus.core.data.agent.OpenChatLink
import kotlinx.coroutines.flow.first

/**
 * What MainActivity does with each intent it's started or resumed with (docs/design/android-bridge.md):
 * a notification's chat, a share, then a launch action, in that order. Kept out of the composable so
 * app/src/test can check it on a plain list. An intent Android re-delivers when the task is reopened from
 * Recents (FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) is a plain launch: it is cleared and opens nothing.
 */
internal object AppIntents {
    /** True for the original launch intent Android replays when the task is reopened from Recents. */
    fun fromHistory(intent: Intent): Boolean = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0

    /**
     * Handles [intent] on [backStack]; [focusAsk] asks home's ask bar to take focus (the tile). [twoPane] reads whether
     * home and its chat show side by side now.
     */
    suspend fun handle(
        intent: Intent,
        backStack: MutableList<NavKey>,
        context: Context,
        share: ShareViewModel,
        twoPane: () -> Boolean = { false },
        focusAsk: () -> Unit,
    ) {
        if (fromHistory(intent)) {
            OpenChatLink.clear(intent)
            intent.action = null
            return
        }
        // A share or a notification tap during setup waits until setup is done: a chat needs a provider.
        snapshotFlow { OnboardingRoute in backStack }.first { !it }
        // A notification opens its chat, unless that chat is already on screen. Only Locus's own
        // notifications carry the token; another app's intent asking for a chat is ignored.
        OpenChatLink.chatId(context, intent)?.let { id -> AppNavigation.openChat(backStack, id) }
        OpenChatLink.clear(intent)
        share.handle(intent) { id, draft -> backStack.add(ChatRoute(id, draft)) }
        LaunchActions.resolve(intent.action)?.let { action ->
            share.reportShortcutUsed(action)
            AppNavigation.launch(backStack, action, newChat = share::newChat, focusAsk = focusAsk, twoPane = twoPane())
        }
        intent.action = null // handle each share once, even after recreation
    }
}
