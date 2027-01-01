package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Muting and unmuting one chat's notifications, for home's menu and the chat's top bar (docs/design/needs-you.md, "A muted chat"). */
@HiltViewModel
class ChatMuteViewModel @Inject constructor(private val settings: SettingsRepository) : ViewModel() {
    val muted: StateFlow<Set<String>> = settings.settings.map { it.mutedChats }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    fun setMuted(conversationId: String, muted: Boolean) {
        viewModelScope.launch { settings.setChatMuted(conversationId, muted) }
    }
}

/** Mutes (true) or unmutes a chat, and says what that means in a short message. */
@Composable
internal fun rememberChatMuter(viewModel: ChatMuteViewModel = hiltViewModel()): (conversationId: String, muted: Boolean) -> Unit {
    val feedback = Locus.feedback
    val mutedMessage = stringResource(R.string.chat_mute_muted)
    val unmutedMessage = stringResource(R.string.chat_mute_unmuted)
    return remember(viewModel, feedback, mutedMessage, unmutedMessage) {
        { id, muted ->
            viewModel.setMuted(id, muted)
            feedback.show(if (muted) mutedMessage else unmutedMessage)
        }
    }
}

/** The menu's entry to mute or unmute [chatId]. */
@Composable
internal fun rememberChatMuteItem(chatId: String, viewModel: ChatMuteViewModel = hiltViewModel()): ChatMenuItem {
    val all by viewModel.muted.collectAsStateWithLifecycle()
    val muter = rememberChatMuter(viewModel)
    val muted = chatId in all
    return ChatMenuItem(stringResource(if (muted) R.string.chat_mute_remove else R.string.chat_mute_add), if (muted) LocusIcons.Bell else LocusIcons.BellOff) { muter(chatId, !muted) }
}

/** "Muted" on a muted chat's row; empty otherwise. */
@Composable
internal fun mutedLabel(row: ConversationRow): String = if (row.muted) stringResource(R.string.chat_mute_label) else ""
