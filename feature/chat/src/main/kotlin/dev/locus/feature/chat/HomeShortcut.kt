package dev.locus.feature.chat

import android.content.res.Resources
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.shortcuts.ChatShortcutPlan
import dev.locus.core.data.shortcuts.ChatShortcuts
import dev.locus.core.data.shortcuts.PinRequest
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.Conversation
import kotlinx.coroutines.launch
import javax.inject.Inject

/** "Add to home screen" for a chat (docs/design/android-bridge.md): asks the launcher to pin the chat's shortcut. */
@HiltViewModel
class HomeShortcutViewModel @Inject constructor(private val shortcuts: ChatShortcuts) : ViewModel() {
    fun supported(): Boolean = shortcuts.canPin()

    fun add(conversationId: String, done: (PinRequest) -> Unit) {
        viewModelScope.launch { done(shortcuts.requestPin(conversationId)) }
    }
}

/** What a chat's menu does for "Add to home screen": [supported] is asked each time the menu opens. */
@Stable
internal class HomeShortcut(val supported: () -> Boolean, val add: (conversationId: String, done: (PinRequest) -> Unit) -> Unit)

@Composable
internal fun rememberHomeShortcut(viewModel: HomeShortcutViewModel = hiltViewModel()): HomeShortcut =
    remember(viewModel) { HomeShortcut(viewModel::supported, viewModel::add) }

/**
 * Whether a chat's menu offers "Add to home screen": the chats the launcher's own chat shortcuts take, locked ones
 * included (their shortcut is "Locus chat"); never an imported archive, a helper, a temporary chat or a scheduled run.
 */
internal fun offersHomeShortcut(chat: Conversation): Boolean = ChatShortcutPlan.pinnable(chat)

/**
 * The menu entry. Where the launcher can't take shortcuts it stays, greyed, with the reason under its name, as the
 * message menu's entries do. The launcher's own dialog confirms; a refusal is said in the screen's short message.
 */
@Composable
internal fun AddToHomeMenuItem(shortcut: HomeShortcut, conversationId: String, close: () -> Unit) {
    val feedback = Locus.feedback
    val resources = LocalResources.current
    val supported = remember(shortcut) { shortcut.supported() }
    DropdownMenuItem(
        text = {
            Column {
                Text(stringResource(R.string.chat_home_screen_add))
                if (!supported) SupportingText(stringResource(R.string.chat_home_screen_unsupported), style = LocusType.rowSupporting)
            }
        },
        leadingIcon = { Icon(LocusIcons.Home, null) },
        enabled = supported,
        onClick = {
            close()
            shortcut.add(conversationId) { result -> homeShortcutProblem(resources, result)?.let { feedback.show(it, Tone.Critical) } }
        },
    )
}

/** What to tell the user after asking the launcher; null when its dialog shows. */
internal fun homeShortcutProblem(resources: Resources, result: PinRequest): String? = when (result) {
    PinRequest.ASKED -> null
    PinRequest.UNSUPPORTED -> resources.getString(R.string.chat_home_screen_unsupported)
    PinRequest.NOT_OFFERED, PinRequest.FAILED -> resources.getString(R.string.chat_home_screen_failed)
}

/** The entry for one chat's own menu (a coding agent's top bar): every such chat can go on the home screen. */
@Composable
internal fun rememberAddToHome(conversationId: String, shortcut: HomeShortcut = rememberHomeShortcut()): @Composable (close: () -> Unit) -> Unit =
    remember(shortcut, conversationId) { { close -> AddToHomeMenuItem(shortcut, conversationId, close) } }
