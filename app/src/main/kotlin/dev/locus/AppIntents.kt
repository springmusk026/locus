package dev.locus

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withStarted
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import dev.locus.core.data.agent.OpenChatLink
import kotlinx.coroutines.flow.first

/**
 * What MainActivity does with each intent it's started or resumed with (docs/design/android-bridge.md):
 * a notification's chat, a share, then a launch action, in that order. Kept out of the composable so
 * app/src/test can check it on a plain list. An intent Android re-delivers when the task is reopened from
 * Recents (FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) is a plain launch: it is cleared and opens nothing.
 *
 * [handle] returns once what the intent opens is on [backStack], so [PendingIntents] keeps the intent until then: a
 * share whose files are still being copied, or a new chat still being made, survives a rotation and the process
 * dying (#715).
 */
internal object AppIntents {
    /** True for the original launch intent Android replays when the task is reopened from Recents. */
    fun fromHistory(intent: Intent): Boolean = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0

    /**
     * True when [intent] only opens Locus: its icon (the launcher's own intent), or Recents. Not one that says where to
     * go, nor a notification of Locus's that means home ([OpenChatLink.markHome]).
     */
    fun fromIcon(intent: Intent): Boolean = fromHistory(intent) ||
        intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER) && !OpenChatLink.opensHome(intent) && !intent.hasExtra(OpenChatLink.EXTRA_CHAT)

    /**
     * Handles [intent] on [backStack]; [focusAsk] asks home's ask bar to take focus (the tile). [twoPane] reads whether
     * home and its chat show side by side now. [key] is the intent's while it waits ([PendingIntents.keyOf]), so the
     * chat it opens is the same one however often it's handled. [onScreen] runs a chat's opening once [backStack] is
     * still the screen's: MainActivity waits until it's started, since after onStop the back stack is saved and a
     * rotation throws this one away. [letOthersGo] is called once only the intent's own work is left to wait for
     * ([PendingIntents.Turn]).
     */
    suspend fun handle(
        intent: Intent,
        backStack: MutableList<NavKey>,
        context: Context,
        share: ShareViewModel,
        twoPane: () -> Boolean = { false },
        key: String? = null,
        onScreen: suspend (open: () -> Unit) -> Unit = { it() },
        letOthersGo: () -> Unit = {},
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
        OpenChatLink.chatId(context, intent)?.let { id -> onScreen { AppNavigation.openChat(backStack, id) } }
        OpenChatLink.clear(intent)
        // From here on only this intent's own work (files, a new chat) is waited for.
        letOthersGo()
        share.handle(intent, key)?.let { opened ->
            val route = ChatRoute(opened.chatId, opened.draft)
            onScreen {
                when {
                    // A chat that was there before, its box handed the text: one screen of it, also when it was open further back.
                    opened.draft == null -> AppNavigation.openChat(backStack, opened.chatId)
                    // A replay of a chat that opened before isn't opened again while it's open: its draft was in its box.
                    opened.replayed -> AppNavigation.openChat(backStack, route)
                    else -> backStack.add(route)
                }
            }
        }
        LaunchActions.resolve(intent.action)?.let { action ->
            share.reportShortcutUsed(action)
            AppNavigation.launch(backStack, action, newChat = { share.newChat(key) }, focusAsk = focusAsk, twoPane = twoPane(), onScreen = onScreen)
        }
        intent.action = null // handle each share once, even after recreation
    }
}

/**
 * Hands each waiting intent to [AppIntents.handle] on [backStack], in turn; one waiting for its files or its new chat
 * holds up none after it. One waiting for setup, or for its chat (a
 * share's files being copied), stays in [pending] when this effect goes with the activity, and runs again on the new
 * back stack. A chat opens only while the activity is started: after onStop the back stack is saved, and what's added
 * to it then is lost with a rotation (#715).
 */
@Composable
internal fun HandleIntents(pending: PendingIntents, backStack: NavBackStack<NavKey>, share: ShareViewModel, twoPane: () -> Boolean, focusAsk: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(pending) {
        pending.handleEach { intent ->
            AppIntents.handle(
                intent, backStack, context, share, twoPane = twoPane, key = pending.keyOf(intent),
                onScreen = { open -> lifecycle.withStarted(open) }, letOthersGo = ::letOthersGo, focusAsk = focusAsk,
            )
        }
    }
}
