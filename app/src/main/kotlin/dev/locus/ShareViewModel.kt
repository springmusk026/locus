package dev.locus

import dev.locus.core.designsystem.UiText
import dev.locus.core.ui.userText
import android.content.Intent
import android.net.Uri
import androidx.core.content.pm.ShortcutManagerCompat
import dev.locus.core.data.shortcuts.ChatShortcuts
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.WorkspaceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Turns something shared to Locus from another app (text, a link, files) into a new chat with a
 * prefilled draft. Files are copied into the workspace's `inbox/` folder, under the rules in
 * SharedImport; a file that can't be imported is named in [failures] instead of dropped. Nothing is
 * sent until the user taps Send. A share's or selection's draft still counts as another app's words once sent, and
 * the copies are deleted if the draft is dropped ([dev.locus.core.data.repository.SharedDrafts]).
 *
 * Its calls return once the chat exists, with the chat to open: the screen that opens it is the one showing then,
 * not the one a rotation threw away while the files were copied (#715). The work runs here, in the activity's
 * scope, so a rotation doesn't stop or restart it; a waiting intent's key ([PendingIntents.keyOf]) finds the same
 * work again, and its record ([IntentResults]) the files and chat it got to before Android stopped Locus.
 */
@HiltViewModel
class ShareViewModel @Inject constructor(
    @param:dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val workspace: WorkspaceRepository,
    private val shortcuts: ChatShortcuts,
    private val results: IntentResults,
    /** Marks the draft as another app's words and tracks its file copies until it's sent or dropped; null in tests that don't need it. */
    private val sharedDrafts: dev.locus.core.data.repository.SharedDrafts? = null,
    /** What a chat shared into has in its box already: the share goes after it. Null in tests that don't need it. */
    private val chatDrafts: dev.locus.core.data.repository.ChatDrafts? = null,
) : ViewModel() {

    private val _failures = MutableStateFlow<List<UiText>>(emptyList())

    /** "name: reason" for each shared file that wasn't imported, in the app's language, until dismissed. */
    val failures: StateFlow<List<UiText>> = _failures.asStateFlow()

    /** Why the last share or new chat opened nothing, until dismissed. */
    val notOpened = NotOpened()

    /** Copies one shared file into `inbox/` and gives its workspace path; tests put a slow copy here. */
    internal var importFile: suspend (Uri) -> String = { workspace.importShared(it, "inbox") }

    /** The work for each waiting intent, by its key, until a screen took its chat. */
    private val inFlight = mutableMapOf<String, Deferred<IntentResults.Opened?>>()

    private companion object {
        /** Selected text beyond this is cut; a selection is a quote, not a document. */
        const val MAX_SELECTED_CHARS = 20_000
    }

    /** A new, empty chat (Workspace's Ask). */
    fun newChat(open: (conversationId: String) -> Unit) {
        viewModelScope.launch { notOpened.unlessOpened { createChat() }?.let(open) }
    }

    /**
     * The new, empty chat of the New chat shortcut or the voice tile, once it exists; null when it couldn't be made.
     * [key] is the waiting intent's: asked again for it, after a rotation or a replay, this is the same chat.
     */
    suspend fun newChat(key: String?): String? = once(key) { record -> record.opened ?: opened(key, createChat(), null) }?.chatId

    /** Puts a draft in the box of a chat that is open already, after what the user has there. */
    val handDraft: (chatId: String, draft: String) -> Unit = { chatId, draft -> chatDrafts?.addOnce(chatId, draft) }

    /** Tells the launcher a static shortcut was used, so it ranks it (ShortcutManagerCompat.reportShortcutUsed). */
    fun reportShortcutUsed(action: String?) {
        val id = when (action) {
            LaunchActions.NEW_CHAT -> "new_chat"
            LaunchActions.VOICE -> "voice"
            LaunchActions.WORKSPACE -> "workspace"
            else -> return
        }
        runCatching { ShortcutManagerCompat.reportShortcutUsed(context, id) }
    }

    fun dismissFailures() {
        _failures.value = emptyList()
    }

    /**
     * The chat [intent] (a share, or a selection's Ask in a new chat) opens and its draft, once the files are copied
     * and the chat exists; no draft for a chat that was there before, whose box has it already; null when there's nothing to open. [key] is the waiting intent's, as for [newChat].
     */
    suspend fun handle(intent: Intent, key: String? = null): IntentResults.Opened? = when (intent.action) {
        // Ask in a new chat, from the text-selection sheet (ProcessTextActivity): the selected text as a new chat's draft.
        Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.trim()?.take(MAX_SELECTED_CHARS)
            ?.takeIf { it.isNotEmpty() }
            // Any app can start that activity with any text: the draft is another app's words, as a share's is (#709).
            ?.let { selected -> once(key) { record -> record.opened ?: createChat().let { id -> markShared(id, emptyList()); opened(key, id, selected) } } }
        Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> share(intent, key)
        else -> null
    }

    private suspend fun share(intent: Intent, key: String?): IntentResults.Opened? {
        // A Direct Share target: the chat the user shared to (dynamic shortcuts, docs/design/android-bridge.md).
        // Any app can name a shortcut, so only one of the chats the share sheet offers now counts.
        val shortcutId = intent.getStringExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID)
        val text = listOfNotNull(WaitingShareFiles.text(intent, Intent.EXTRA_SUBJECT), WaitingShareFiles.text(intent, Intent.EXTRA_TEXT)).joinToString("\n").trim()
        val uris = WaitingShareFiles.streams(intent)
        if (text.isEmpty() && uris.isEmpty()) {
            notOpened.say(R.string.app_share_nothing)
            return null
        }
        return once(key) { record ->
            // A replay of a share that already opened its chat: as recorded, and its files not tracked again, since
            // its draft may have been sent since and its files be the message's (#709). Its mark: see [once].
            record.opened ?: run {
                val files = importAll(key, uris, record.imported)
                draft(context, text, files).takeIf { it.isNotBlank() }?.let { draft ->
                    // Into that chat when it still exists (the draft waits for Send there too), else a new one.
                    val target = shortcuts.shareTarget(shortcutId)?.let { conversations.get(it) }?.takeIf { !it.hidden }?.id
                    // Marked before the record is written, so a record never names a chat this process didn't mark.
                    if (target == null) createChat().let { id -> markShared(id, files); opened(key, id, draft) } else {
                        markShared(target, files)
                        // Handed to its composer, which may be open further back: a second screen of the chat with the text
                        // would leave the first one writing its own, older box over the draft.
                        chatDrafts?.addOnce(target, draft)
                        opened(key, target, null, shared = true)
                    }
                }
            }
        }
    }

    /** Another app wrote [chatId]'s draft, and [files] are gone if it's dropped ([dev.locus.core.data.repository.SharedDrafts], #709). */
    private fun markShared(chatId: String, files: List<String>) {
        sharedDrafts?.shared(chatId, files)
    }

    /**
     * [work]'s result, given what [key]'s intent did before; the work already running for [key] when there is one.
     * A failure opens nothing and says so ([notOpened]): the intent is then dropped, so it can't fail again at every start.
     *
     * A recorded chat that another app's words opened is marked again, without its files, when this process hasn't
     * marked it yet, that is when Locus was stopped after it opened (#745): the mark is kept in memory only. That may
     * mark a message the user wrote after sending the shared one, which only taints a run that didn't need it;
     * leaving the files out means a copy a sent message names is never deleted. Within one process a replay keeps
     * the mark as it is, so a draft already sent isn't marked twice.
     */
    private suspend fun once(key: String?, work: suspend (IntentResults.Record) -> IntentResults.Opened?): IntentResults.Opened? {
        val job = key?.let(inFlight::get) ?: viewModelScope.async {
            notOpened.unlessOpened {
                val record = key?.let { results.read(it) } ?: IntentResults.Record()
                record.opened?.takeIf { it.shared && key != null && results.firstHere(key) }?.let { sharedDrafts?.shared(it.chatId) }
                work(record)
            }
        }.also { job -> key?.let { inFlight[it] = job } }
        val opened = job.await()
        // Taken: asked again for [key] (a replay of a saved state from before it opened), the record answers.
        key?.let(inFlight::remove)
        return opened
    }

    /** Copies [uris] into `inbox/`, but those [done] had copied already; their paths, and the files that failed in [failures]. */
    private suspend fun importAll(key: String?, uris: List<Uri>, done: Map<String, String>): List<String> {
        val files = mutableListOf<String>()
        val failed = mutableListOf<UiText>()
        for (uri in uris) {
            done[uri.toString()]?.let { files += it; continue }
            try {
                val path = importFile(uri)
                key?.let { results.imported(it, uri, path) }
                files += path
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed += failureLine(uri.lastPathSegment, e)
            }
        }
        if (failed.isNotEmpty()) _failures.value = failed
        return files
    }

    private suspend fun createChat(): String = conversations.create(settings.current().defaultProviderId).id

    /** [chatId] with [draft], recorded for [key]'s intent so a replay opens it rather than another. */
    private suspend fun opened(key: String?, chatId: String, draft: String?, shared: Boolean = draft != null): IntentResults.Opened {
        key?.let { results.opened(it, chatId, draft, shared) }
        return IntentResults.Opened(chatId, draft, shared = shared)
    }
}

/** The draft a share opens with: its [text], then the workspace paths of its [files]. */
private fun draft(context: android.content.Context, text: String, files: List<String>): String = buildString {
    if (text.isNotEmpty()) append(text)
    if (files.isNotEmpty()) {
        if (isNotEmpty()) append("\n\n")
        // The user's own draft, so in the app's language.
        append(context.getString(R.string.app_share_draft_files, files.joinToString()))
    }
}

/** One failed file: its name (or "A file") and why, the engine's words in the app's language ([userText]). */
private fun failureLine(name: String?, e: Exception): UiText = UiText.Res(
    R.string.app_share_failure_line,
    name?.let(UiText::Plain) ?: UiText.Res(R.string.app_share_a_file),
    e.userText(UiText.Res(R.string.app_share_unreadable)),
)
