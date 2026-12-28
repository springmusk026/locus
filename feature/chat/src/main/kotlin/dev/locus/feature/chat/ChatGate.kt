package dev.locus.feature.chat

import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.designsystem.ErrorState
import dev.locus.core.designsystem.LocalDetailPane
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.model.Conversation
import dev.locus.feature.chat.agents.ExternalChatRoute
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn

/** Which screen a chat id opens (docs/design/unified-agent-chats.md, "One route"). */
enum class ChatKind {
    /** Not looked up yet. */
    LOADING,

    /** No such chat: deleted before it was opened (a stale shortcut, link or notification). */
    MISSING,

    /** Locus's own chat. */
    LOCUS,

    /** An external coding agent's chat ([Conversation.external]). */
    AGENT,
}

/**
 * The kind after [conversation] was read, given the one shown so far. A chat deleted while open keeps its
 * screen, which says so itself and goes back; only a chat that was never found is [ChatKind.MISSING]. Pure.
 */
internal fun nextChatKind(previous: ChatKind, conversation: Conversation?): ChatKind = when {
    conversation == null -> if (previous == ChatKind.LOADING || previous == ChatKind.MISSING) ChatKind.MISSING else previous
    conversation.external -> ChatKind.AGENT
    else -> ChatKind.LOCUS
}

/** Decides, from the conversation row, whether a chat id is Locus's chat or an agent's; before any chat view model exists. */
@HiltViewModel(assistedFactory = ChatGateViewModel.Factory::class)
class ChatGateViewModel @AssistedInject constructor(
    @Assisted conversationId: String,
    conversations: ConversationRepository,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(conversationId: String): ChatGateViewModel
    }

    val kind: StateFlow<ChatKind> = conversations.observe(conversationId)
        .runningFold(ChatKind.LOADING, ::nextChatKind)
        .stateIn(viewModelScope, SharingStarted.Eagerly, ChatKind.LOADING)

    /**
     * How many times this chat became an agent's while open (picked in its empty Locus chat, given back, picked
     * again): each time gets a fresh agent chat view model, since the one before let its agent go.
     */
    val agentTurn: StateFlow<Int> = kind.runningFold(ChatKind.LOADING to 0) { (before, n), now ->
        now to if (now == ChatKind.AGENT && before != ChatKind.AGENT) n + 1 else n
    }.map { it.second }.stateIn(viewModelScope, SharingStarted.Eagerly, 0)
}

/** Where a chat's links go: the app's navigation, for either kind of chat. */
class ChatGateNavigation(
    val onBack: () -> Unit,
    val onOpenBrowser: () -> Unit = {},
    /** The interactive terminal (a Locus chat's terminal panel). */
    val onOpenTerminal: () -> Unit = {},
    /** The terminal with a command typed in (an agent's sign-in or install). */
    val onOpenTerminalCommand: (String) -> Unit = {},
    /** Workspace → Linux, to set it up. */
    val onOpenLinux: () -> Unit = {},
    /** Another chat, with a draft for its composer. */
    val onOpenChat: (id: String, draft: String?) -> Unit = { _, _ -> },
    /** The chat a draft was just moved to: back to it when it's open further down, else on top (docs/design/move-draft.md). */
    val onOpenMovedDraft: (String) -> Unit = { onOpenChat(it, null) },
    val onOpenProject: (String) -> Unit = {},
    /** A project's editor: a failure banner's way to the project's backup models (docs/design/fallbacks.md). */
    val onEditProject: (String) -> Unit = onOpenProject,
    val onOpenActivity: (dev.locus.core.model.TaskActivityFilter) -> Unit = {},
    /** A workspace file in Locus's viewer, at a line when given. */
    val onOpenWorkspaceFile: (path: String, line: Int?) -> Unit = { _, _ -> },
    /** The workspace's trash, where Restore is (a Locus chat's sync conflict banner). */
    val onOpenWorkspaceTrash: () -> Unit = {},
    /** The Agents screen, for a project's agents or all (the model sheet's "Set up coding agents"). */
    val onOpenAgents: (projectId: String?) -> Unit = {},
    /** Library → Memory at what a "Noted" row saved (docs/design/learning.md). */
    val onOpenMemory: (String) -> Unit = {},
    /** Tasks, opening a new task's sheet on what the chat left for it (docs/design/scheduled-runs.md, "From a chat"). */
    val onOpenTasks: (() -> Unit)? = null,
    /** A web page in Locus's own browser, the user's own browsing: a reply's source (docs/design/web-sources.md). */
    val onOpenWebPage: ((String) -> Unit)? = null,
)

/**
 * Any chat by id (docs/design/unified-agent-chats.md): Locus's chat ([ChatRoute]) or an external agent's
 * ([ExternalChatRoute]), decided from the conversation before either screen's view model is made, with
 * loading and "this chat is gone" states of its own. The app wraps it in the chat lock gate, so a locked
 * agent chat asks to unlock like any other. [focusAsk] goes up each time the open chat is asked for [focusMessageId].
 */
@Composable
fun UnifiedChatRoute(
    conversationId: String,
    navigation: ChatGateNavigation,
    draft: String? = null,
    focusMessageId: String? = null,
    focusAsk: Int = 0,
    startVoice: Boolean = false,
    viewModel: ChatGateViewModel = hiltViewModel<ChatGateViewModel, ChatGateViewModel.Factory>(key = "chat-gate:$conversationId") { it.create(conversationId) },
) {
    val kind by viewModel.kind.collectAsStateWithLifecycle()
    val agentTurn by viewModel.agentTurn.collectAsStateWithLifecycle()
    // A start in this chat isn't there yet while it's looked up: either screen says when it is (docs/design/app-start.md).
    if (kind == ChatKind.LOADING) ReportDrawnWhen { false }
    when (kind) {
        ChatKind.LOCUS -> ChatRoute(
            conversationId = conversationId,
            draft = draft,
            onBack = navigation.onBack,
            onOpenBrowser = navigation.onOpenBrowser,
            onOpenTerminal = navigation.onOpenTerminal,
            onOpenChat = navigation.onOpenChat,
            onOpenMovedDraft = navigation.onOpenMovedDraft,
            onOpenProject = navigation.onOpenProject,
            onEditProject = navigation.onEditProject,
            focusMessageId = focusMessageId,
            focusAsk = focusAsk,
            startVoice = startVoice,
            onOpenWorkspaceFile = { path -> navigation.onOpenWorkspaceFile(path, null) },
            onOpenWorkspaceTrash = navigation.onOpenWorkspaceTrash,
            onOpenActivity = navigation.onOpenActivity,
            onOpenMemory = navigation.onOpenMemory,
            onOpenTasks = navigation.onOpenTasks,
            onOpenWebPage = navigation.onOpenWebPage,
            agentLinks = AgentPickActions(
                openAgents = { navigation.onOpenAgents(null) },
                openLinux = navigation.onOpenLinux,
                openTerminal = navigation.onOpenTerminalCommand,
            ),
        )
        ChatKind.AGENT -> ExternalChatRoute(
            chatId = conversationId,
            onBack = navigation.onBack,
            onOpenTerminal = navigation.onOpenTerminalCommand,
            onOpenLinux = navigation.onOpenLinux,
            onOpenWorkspaceFile = navigation.onOpenWorkspaceFile,
            onOpenChat = { id -> navigation.onOpenChat(id, null) },
            onSwitchChat = navigation.onOpenChat,
            draft = draft,
            // A search result opens at its message, and the Voice shortcut dictates, as in a Locus chat.
            focusMessageId = focusMessageId,
            focusAsk = focusAsk,
            startVoice = startVoice,
            onOpenProject = navigation.onOpenProject,
            // A chat turned into an agent's a second time gets a new view model: the first let its agent go.
            viewModel = hiltViewModel<dev.locus.feature.chat.agents.ExternalChatViewModel, dev.locus.feature.chat.agents.ExternalChatViewModel.Factory>(
                key = if (agentTurn <= 1) conversationId else "$conversationId#$agentTurn",
            ) { it.create(conversationId) },
        )
        ChatKind.LOADING, ChatKind.MISSING -> ChatGateState(kind, navigation.onBack)
    }
}

/**
 * The gate's own states: a spinner while the chat is looked up, or that it's gone with Back. Beside home's list
 * ([LocalDetailPane]) there is no back arrow, as in a chat's header; the gone chat's Back closes it there.
 */
@Composable
internal fun ChatGateState(kind: ChatKind, onBack: () -> Unit) {
    LocusScreen(title = "", onBack = if (LocalDetailPane.current) null else onBack) { padding ->
        if (kind == ChatKind.MISSING) {
            ErrorState(
                stringResource(R.string.external_gone_title),
                stringResource(R.string.external_gone_body),
                onRetry = null,
                modifier = Modifier.padding(padding),
                action = { OutlinedButton(onClick = onBack) { Text(stringResource(R.string.external_back)) } },
            )
        } else {
            LoadingState(Modifier.padding(padding))
        }
    }
}
