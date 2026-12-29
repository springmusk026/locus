package dev.locus

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.core.content.edit
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation3.runtime.NavKey
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.di.IoDispatcher
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * The chat that was open last, for "Start in the last chat" (Settings → Appearance; docs/design/app-start.md). Its id is
 * kept in a small file of its own, only while the setting is on: not in the settings, which every backup holds.
 */
class LastChat @Inject constructor(
    @ApplicationContext context: Context,
    private val settings: SettingsRepository,
    private val conversations: ConversationRepository,
    private val appLock: AppLock,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) {
    private val prefs by lazy { context.getSharedPreferences("last_chat", Context.MODE_PRIVATE) }

    /** [conversationId] is open. A chat Locus wouldn't start in ([startable]) leaves the one before it. */
    suspend fun opened(conversationId: String) {
        if (startable(conversationId)) withContext(io) { prefs.edit { putString(KEY, conversationId) } }
    }

    /** Forgets the chat: the setting is off. */
    suspend fun forget() = withContext(io) { if (prefs.contains(KEY)) prefs.edit { remove(KEY) } }

    /** The chat to start in, as things stand once Locus isn't locked: one deleted before the unlock isn't it. Null for home. */
    suspend fun toStartIn(): String? {
        if (!settings.current().appearance.startInLastChat) return null
        appLock.status.first { it != null && !it.appLocked }
        return withContext(io) { prefs.getString(KEY, null) }?.takeIf { startable(it) }
    }

    /** Not a deleted, temporary, helper or locked chat: those only open when the user picks them. A coding agent's chat is one like any other. */
    private suspend fun startable(id: String): Boolean {
        val chat = conversations.get(id) ?: return false
        return !chat.temporary && chat.parentConversationId == null && id !in appLock.storedSettings().lockedChats
    }

    private companion object {
        const val KEY = "chat"
    }
}

/** What [StartChatViewModel] found: the chat to start in, or null for home. */
data class StartChat(val conversationId: String?)

/** Decides once per app start which chat Locus may open in, and remembers the open one while the setting is on. */
@HiltViewModel
class StartChatViewModel @Inject constructor(private val lastChat: LastChat, settings: SettingsRepository) : ViewModel() {
    /** Null until it's known; then fixed. */
    val start: StateFlow<StartChat?> = flow { emit(StartChat(lastChat.toStartIn())) }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val open = MutableStateFlow<String?>(null)

    init {
        val on = settings.settings.map { it.appearance.startInLastChat }.distinctUntilChanged()
        viewModelScope.launch {
            // Turned on with a chat open: that chat counts, too.
            combine(on, open, ::Pair).collectLatest { (enabled, chat) ->
                if (!enabled) lastChat.forget() else if (chat != null) lastChat.opened(chat)
            }
        }
    }

    /** [conversationId] is the chat nearest the top of the back stack; null when none is open. */
    fun chatOpen(conversationId: String?) {
        open.value = conversationId
    }
}

/**
 * The screens Locus starts with: setup, or home, with [chat] over it when Locus was opened [fromIcon], so Back goes home.
 * Null while [chat] isn't known yet and matters. Anything else that opened Locus (a share, a shortcut, a widget, a
 * notification) goes where it says, over home ([AppIntents]).
 */
internal fun startScreens(needsOnboarding: Boolean?, fromIcon: Boolean, chat: StartChat?): List<NavKey>? = when {
    needsOnboarding == null -> null
    needsOnboarding -> listOf(OnboardingRoute)
    !fromIcon -> listOf(ConversationsRoute)
    else -> chat?.let { listOfNotNull(ConversationsRoute, it.conversationId?.let(::ChatRoute)) }
}

/** [startScreens] for this start, once the chat Locus may open in is known. */
@Composable
internal fun startScreensNow(needsOnboarding: Boolean?, fromIcon: Boolean, startChat: StartChatViewModel = hiltViewModel()): List<NavKey>? =
    startScreens(needsOnboarding, fromIcon, startChat.start.collectAsStateWithLifecycle().value)

/** Tells [startChat] which chat is nearest the top of [backStack], for the next start. */
@Composable
internal fun RememberOpenChat(backStack: List<NavKey>, startChat: StartChatViewModel = hiltViewModel()) {
    val openChat = backStack.lastOrNull { it.chatId != null }?.chatId
    LaunchedEffect(openChat) { startChat.chatOpen(openChat) }
}
