package dev.locus.feature.chat.agents

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.acp.AgentInstall
import dev.locus.core.data.acp.AgentSignIn
import dev.locus.core.data.acp.ExternalAgentSession
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.repository.ChangeRepository
import dev.locus.core.data.repository.TrackedChange
import dev.locus.feature.chat.ChangeActions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** What the chat's header and empty state say about the agent: its name, logo and where it runs. */
data class ExternalChatHeader(val title: String, val spec: ExternalAgentSpec, val where: ExternalWhere)

/** An external-agent chat (docs/design/external-agents.md, "The chat"). The agent itself lives in [ExternalAgents]. */
// One small function per action in the chat (send, stop, permissions, sign-in); each forwards to the session or
// [ExternalAgents], so grouping them elsewhere would add a layer without removing any.
@Suppress("TooManyFunctions")
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@HiltViewModel(assistedFactory = ExternalChatViewModel.Factory::class)
class ExternalChatViewModel @AssistedInject constructor(
    @Assisted private val chatId: String,
    private val external: ExternalAgents,
    private val changes: ChangeRepository,
) : ViewModel() {
    private val session = MutableStateFlow<ExternalAgentSession?>(null)

    /** False until the chat is looked up; then [header] null means it's gone (deleted elsewhere). */
    private val _found = MutableStateFlow<Boolean?>(null)
    val found: StateFlow<Boolean?> = _found.asStateFlow()

    val state: StateFlow<ExternalChatState> = session.flatMapLatest { it?.state ?: emptyFlow() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ExternalChatState())

    val header: StateFlow<ExternalChatHeader?> = session.flatMapLatest { s ->
        if (s == null) emptyFlow() else external.chats.map { rows -> ExternalChatHeader(rows.firstOrNull { it.id == chatId }?.title ?: s.spec.name, s.spec, s.where) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The files the agent wrote through Locus, by turn (a user message's key). */
    val changed: StateFlow<Map<String, List<TrackedChange>>> = changes.observe(chatId).map { list -> list.groupBy { it.turnId } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val install: StateFlow<AgentInstall?> = external.install

    /** The sign-in running in Locus's Linux, when it's this chat's agent's. */
    val signIn: StateFlow<AgentSignIn?> = combine(external.signIns.current, session) { current, s -> current?.takeIf { s != null && it.agentId == s.spec.id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Files the user undid since the last message: the agent is told before the next one, as Locus's own agent is. */
    private val undone = linkedSetOf<String>()

    init {
        viewModelScope.launch {
            val s = external.open(chatId)
            _found.value = s != null
            session.value = s
        }
    }

    fun send(text: String) {
        val s = session.value ?: return
        if (s.state.value.transcript.items.none { it is ExternalItem.User }) {
            // The chat is named after its first message, as a Locus chat is.
            viewModelScope.launch { external.rename(chatId, text.trim().lineSequence().first().take(TITLE_CHARS)) }
        }
        val preface = undone.takeIf { it.isNotEmpty() }?.let { "[Locus: the user undid your changes to ${it.joinToString(", ")}. Read those files again before you change them.]" }
        undone.clear()
        s.send(text, preface)
    }

    fun stop() = session.value?.stop()

    fun answer(id: Long, optionId: String?) = session.value?.answer(id, optionId)

    fun setMode(modeId: String) = session.value?.setMode(modeId)

    fun authenticate(methodId: String) = session.value?.authenticate(methodId)

    fun reconnect() = session.value?.reconnect()

    fun retry() = session.value?.retry()

    fun dismissFailure() = session.value?.dismissFailure()

    /** Starts the agent without Locus's sign-in check, for when the user knows it's signed in another way. */
    fun tryAnyway() = session.value?.reconnect(anyway = true)

    fun startSignIn() {
        val s = session.value ?: return
        external.signIn(s.spec.id)
    }

    fun submitSignIn(code: String) = external.signIns.submit(code)

    fun answerSignIn(yes: Boolean) = external.signIns.answer(yes)

    fun cancelSignIn() = external.signIns.cancel()

    fun dismissSignIn() = external.signIns.dismiss()

    /** Signed in: the agent starts again and the message that was waiting goes by itself. */
    fun signedIn() {
        external.signIns.dismiss()
        session.value?.reconnect()
    }

    fun install() {
        val s = session.value ?: return
        external.install(s.spec.id)
    }

    fun dismissInstall() = external.dismissInstall()

    fun delete(onDone: () -> Unit) {
        viewModelScope.launch {
            external.delete(chatId)
            onDone()
        }
    }

    /** The changes card's checks and Undo, for the agent's writes. */
    val changeActions = ChangeActions(
        check = { changes.check(it) },
        checkTurn = { changes.checkTurn(chatId, it) },
        undo = { ids -> undo(ids = ids) },
        undoTurn = { turn -> undo(turnId = turn) },
    )

    private fun undo(ids: List<Long> = emptyList(), turnId: String? = null) {
        viewModelScope.launch {
            val paths = runCatching { if (turnId != null) changes.undoTurn(chatId, turnId) else changes.undo(ids) }.getOrDefault(emptyList())
            undone += paths
        }
    }

    override fun onCleared() {
        // The agent stops once it's idle: leaving the chat doesn't cut a running turn short.
        external.left(chatId)
    }

    @AssistedFactory
    interface Factory {
        fun create(chatId: String): ExternalChatViewModel
    }

    private companion object {
        const val TITLE_CHARS = 60
    }
}
