package dev.locus.feature.chat

import android.content.Context
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.speech.OwnVoiceSpeech
import dev.locus.core.data.speech.SpeechPlayer
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.AppLockStatus
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Conversation
import dev.locus.core.model.VoiceSettings
import dev.locus.feature.chat.voice.MicTurn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** The chat being read, as the bar may name it: [title] is null for a locked chat, and while the lock isn't known yet. */
internal data class ReadingChat(val chatId: String, val title: String?)

/**
 * Holds the app's [ReadAloud] for as long as Locus is open (its activity, rotations included), and ends a reading when
 * Locus or its chat is locked, its chat is deleted, or dictation listens. Voice mode and the chats stop it themselves.
 */
@HiltViewModel
class ReadAloudViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val conversations: ConversationRepository,
    /** Lazy: this view model is there from Locus's first frame, and the deletes bring the agent's whole graph (docs/design/app-start.md). */
    private val deletes: dagger.Lazy<StagedChatDeletes>,
    private val appLock: AppLock,
    private val settings: SettingsRepository,
    ownVoice: OwnVoiceSpeech,
    player: SpeechPlayer,
) : ViewModel() {
    private val _messages = Channel<Pair<String, Tone>>(Channel.UNLIMITED)

    /** What couldn't be read, or the own voice's first failure. */
    internal val messages: Flow<Pair<String, Tone>> = _messages.receiveAsFlow()

    internal val reader: ReadAloud

    init {
        lateinit var own: OwnSpeech
        own = OwnSpeech(ownVoice::audio, player) { problem ->
            ownVoiceFailedText(context.resources, problem) { ownVoice.firstTimeGone(own.settings.own) }?.let { _messages.trySend(it to Tone.Caution) }
        }
        reader = ReadAloud(context, viewModelScope, own) { _messages.trySend(it to Tone.Critical) }
    }

    private val controls = ReadAloudControls(context, reader) { guarded(appLock.status.value) }

    /** Lock Locus or the chat's own lock stands before the reply being read; also until the lock is known. */
    private fun guarded(lock: AppLockStatus?): Boolean = lock == null || lock.available && (lock.enabled || lock.isLockedChat(reader.reading?.chatId))

    private val chatId: Flow<String?> = snapshotFlow { reader.reading?.chatId }

    @OptIn(ExperimentalCoroutinesApi::class)
    internal val chat: StateFlow<ReadingChat?> = chatId.flatMapLatest { id ->
        if (id == null) return@flatMapLatest flowOf(null)
        combine(conversations.observe(id), appLock.status) { chat, lock -> ReadingChat(id, chat?.title?.takeUnless { lock == null || lock.isLockedChat(id) }) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Settings → Voice, for the bar's speed and the question cards' dictation. */
    internal val voice: StateFlow<VoiceSettings> = settings.settings.map { it.voice }.stateIn(viewModelScope, SharingStarted.Eagerly, VoiceSettings())

    /** The voice for chat [id], as the setting and the chat's provider are now. */
    private fun voiceOf(id: String): Flow<VoiceSettings> =
        combine(settings.settings, conversations.observe(id).filterNotNull(), ::replyVoice).distinctUntilChanged()

    init {
        viewModelScope.launch { appLock.status.collectLatest { lock -> snapshotFlow { reader.player(guarded(lock)) }.collect(controls::show) } }
        viewModelScope.launch { MicTurn.dictating.collect { if (it) reader.stop() } }
        viewModelScope.launch { chatId.collectLatest { id -> if (id != null) voiceOf(id).collect(reader::follow) } }
        viewModelScope.launch {
            chatId.collectLatest { id ->
                if (id != null) {
                    awaitGone(id)
                    reader.stop()
                }
            }
        }
    }

    /** Returns when chat [id] is deleted (its Undo may still be offered), or locked, or Locus is. */
    private suspend fun awaitGone(id: String) {
        var begun: AppLockStatus? = null
        combine(conversations.observe(id), deletes.get().hidden, appLock.status.filterNotNull()) { chat, deleted, lock ->
            val before = begun ?: lock.also { begun = it }
            chat == null || id in deleted || lockEndsReading(before, lock, id)
        }.first { it }
    }

    /** The bar's speed is the one in Settings → Voice, for the next reply too. */
    internal fun setSpeed(rate: Float) {
        viewModelScope.launch { settings.setVoice { it.copy(speechRate = rate) } }
    }

    override fun onCleared() {
        reader.stop()
        // The scope that follows the reader is closed by now.
        controls.show(null)
    }
}

/** The voice for [chat]'s replies, as its screen has it: a coding agent's have the plain setting. */
internal fun replyVoice(settings: AppSettings, chat: Conversation): VoiceSettings =
    if (chat.external) settings.voice else settings.voice.forChat(settings.provider(chat.providerId))

/**
 * Whether the lock ends a reading of chat [chatId] that began under [before]: Locus shows its lock screen, the chat was
 * locked since, or it is a locked chat whose session ended, so that opening it asks again. A locked chat the user has
 * open may be read.
 */
internal fun lockEndsReading(before: AppLockStatus, now: AppLockStatus, chatId: String): Boolean =
    now.appLocked || now.isLockedChat(chatId) && (!before.isLockedChat(chatId) || before.sessionKey != now.sessionKey)
