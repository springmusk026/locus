package dev.locus.feature.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.BackupRules
import dev.locus.core.model.BackupUse
import dev.locus.core.model.Conversation
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * One chat's backup choice (docs/design/fallbacks.md, "Per project and chat"), kept apart from the chat's own view
 * model: what its options sheet shows, and the choice saved. Read from the settings and the chat as they change, so
 * a chat moved into a project, or its project's choice changed, shows at once.
 */
@HiltViewModel(assistedFactory = ChatBackupViewModel.Factory::class)
class ChatBackupViewModel @AssistedInject constructor(
    @Assisted private val conversationId: String,
    conversations: ConversationRepository,
    private val settings: SettingsRepository,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(conversationId: String): ChatBackupViewModel
    }

    /** What the sheet shows; null where the chat uses no backups (on the phone's model, a coding agent's) or is gone. */
    internal val choice: StateFlow<ChatBackupChoice?> = combine(settings.settings, conversations.observe(conversationId), ::choiceFor)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Saves the chat's own choice; one looser than its project's isn't stored (the sheet doesn't offer it). */
    fun set(use: BackupUse) {
        val allowed = choice.value?.allows(use) ?: return
        if (allowed) viewModelScope.launch { settings.setChatBackupUse(conversationId, use) }
    }

    internal companion object {
        /** [chat]'s choice in [s]; null for a chat with no backups to choose: one on the phone's model, or a coding agent's. */
        fun choiceFor(s: AppSettings, chat: Conversation?): ChatBackupChoice? {
            if (chat == null || chat.external) return null
            return s.provider(chat.providerId)?.takeIf { it.format != ApiFormat.ON_DEVICE }?.let {
                ChatBackupChoice(
                    own = BackupRules.ofChat(s, chat.id),
                    project = chat.projectId?.let { id -> BackupRules.ofProject(s, id) },
                    noBackups = s.fallbackModels.none { ref -> s.providers.any { p -> p.id == ref.providerId && p.format != ApiFormat.ON_DEVICE } },
                )
            }
        }
    }
}
