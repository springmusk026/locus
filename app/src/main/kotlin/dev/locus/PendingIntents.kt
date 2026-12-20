package dev.locus

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.agent.OpenChatLink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.mapNotNull
import javax.inject.Inject

/**
 * The intents MainActivity was started or resumed with that haven't been handled yet: a notification's chat, a
 * share, a launch action (the voice tile, a widget, a shortcut). One waits here while setup runs ([AppIntents.handle]
 * waits for it). The intents themselves are kept while the process lives (this lives in an activity-scoped
 * ViewModel, so a rotation or a dark-mode switch keeps them); [state] keeps a bounded copy of each ([savedCopy]) for
 * after the process died while the user was away (#678). Each is dropped once handled, so none is handled twice.
 */
internal class PendingIntents(private val state: SavedStateHandle) {
    /** After the process died, the copies [state] kept. */
    private val waiting = MutableStateFlow<List<Intent>>(state.get<ArrayList<Intent>>(KEY).orEmpty())

    /** Adds [intent] after those already waiting; past [MAX_WAITING], the oldest goes. */
    fun offer(intent: Intent) = keep((waiting.value + intent).takeLast(MAX_WAITING))

    /**
     * Hands each waiting intent to [handle], oldest first, as they come, until cancelled. One is dropped only once
     * [handle] has returned: cancelled while it waits for setup (the activity went), it stays for the next collector.
     */
    suspend fun handleEach(handle: suspend (Intent) -> Unit) {
        // A state flow gives the latest list once handle returns, so the intent just dropped never comes twice.
        waiting.mapNotNull { it.firstOrNull() }.collect { intent ->
            handle(intent)
            keep(waiting.value.filterNot { it === intent })
        }
    }

    private fun keep(intents: List<Intent>) {
        waiting.value = intents
        // The saved state goes through Binder with the activity's: never a share's whole payload.
        state[KEY] = ArrayList(intents.map { savedCopy(it) })
    }

    companion object {
        const val KEY = "dev.locus.waiting_intents"

        /** More than a user can start during one setup; a bound keeps the saved state small. */
        const val MAX_WAITING = 4

        /** Shared and selected text kept in the saved state: ShareViewModel's cap on a selection. */
        const val MAX_TEXT_CHARS = 20_000

        /** A shared subject kept in the saved state. */
        const val MAX_SUBJECT_CHARS = 1_000

        /** Shared files (and clip items) kept in the saved state, per share. */
        const val MAX_STREAMS = 50

        /** The characters those files' URIs may take in all, per list. */
        const val MAX_URI_CHARS = 5_000

        /** A MIME type or a shortcut id longer than this is nobody's real one. */
        private const val MAX_NAME_CHARS = 256

        /**
         * What of [intent] the saved state keeps: what [AppIntents.handle] and [ShareViewModel.handle] read, bounded.
         * The action and flags (a launch action, and whether Android replayed it from Recents); a notification's
         * chat and token, as they came ([OpenChatLink.carry], so the token is still checked when it is handled);
         * selected text; a share's subject, text, files, Direct Share shortcut and the clip's file URIs. Nothing
         * else: no HTML text, no bitmaps or other apps' extras, no data URI (none of it is read).
         */
        fun savedCopy(intent: Intent): Intent {
            val copy = Intent(intent.action).setFlags(intent.flags)
            intent.type?.takeIf { it.length <= MAX_NAME_CHARS }?.let(copy::setType)
            OpenChatLink.carry(intent, copy)
            when (intent.action) {
                Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.let {
                    copy.putExtra(Intent.EXTRA_PROCESS_TEXT, it.toString().trim().take(MAX_TEXT_CHARS))
                }
                Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> copyShare(intent, copy)
            }
            return copy
        }

        private fun copyShare(intent: Intent, copy: Intent) {
            intent.getStringExtra(Intent.EXTRA_SUBJECT)?.let { copy.putExtra(Intent.EXTRA_SUBJECT, it.take(MAX_SUBJECT_CHARS)) }
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let { copy.putExtra(Intent.EXTRA_TEXT, it.take(MAX_TEXT_CHARS)) }
            intent.getStringExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID)?.takeIf { it.length <= MAX_NAME_CHARS }?.let {
                copy.putExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID, it)
            }
            if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let {
                    copy.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(bounded(it)))
                }
            } else {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { uri ->
                    bounded(listOf(uri)).firstOrNull()?.let { copy.putExtra(Intent.EXTRA_STREAM, it) }
                }
            }
            val uris = bounded(intent.clipData?.let { clip -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri } }.orEmpty())
            if (uris.isNotEmpty()) {
                copy.clipData = ClipData.newRawUri("", uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            }
        }

        /** The first of [uris], at most [MAX_STREAMS] and [MAX_URI_CHARS] characters in all. */
        private fun bounded(uris: List<Uri>): List<Uri> {
            var chars = 0
            return uris.asSequence().take(MAX_STREAMS).takeWhile { uri -> chars += uri.toString().length; chars <= MAX_URI_CHARS }.toList()
        }
    }
}

/** [PendingIntents] for MainActivity: scoped to the activity, so the waiting intents outlive its recreation. */
@HiltViewModel
class LaunchIntentsViewModel @Inject constructor(state: SavedStateHandle) : ViewModel() {
    internal val pending = PendingIntents(state)
}
