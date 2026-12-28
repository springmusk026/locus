package dev.locus

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.agent.OpenChatLink
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import javax.inject.Inject

/**
 * The intents MainActivity was started or resumed with that haven't been handled yet: a notification's chat, a
 * share, a launch action (the voice tile, a widget, a shortcut). One waits here while setup runs ([AppIntents.handle]
 * waits for it). The intents themselves are kept while the process lives (this lives in an activity-scoped
 * ViewModel, so a rotation or a dark-mode switch keeps them); [state] keeps a bounded copy of each ([savedCopy]) for
 * after the process died while the user was away (#678). A share with more files or text than that copy holds keeps its
 * whole file list and text in [files] too, named in its copy, so none of it is lost (#696). Each is dropped once handled, so
 * none is handled twice. Handled means its chat is on screen, so one Android stops while its files are still being
 * copied is replayed; each has a key, kept in its copy, under which [results] keeps what it did so far, so the replay
 * opens the same chat (#715).
 */
internal class PendingIntents(
    private val state: SavedStateHandle,
    private val files: WaitingShareFiles? = null,
    private val results: IntentResults? = null,
) {
    /** The name of each waiting share's whole file list in [files], for those whose saved copy can't hold it. */
    private val listed = java.util.IdentityHashMap<Intent, String>()

    /** Each waiting intent's key: its record's name in [results], and what ShareViewModel knows its work by. */
    private val keys = java.util.IdentityHashMap<Intent, String>()

    /** After the process died, the copies [state] kept, with their whole file lists back. */
    private val waiting = MutableStateFlow(restored(state.get<Any?>(KEY)))

    init {
        // A saved state without an intent is what a replay would start from, so its record can go once one is written.
        // Not when the intent is dropped: one dropped after onStop is still in the saved state Android keeps.
        state.setSavedStateProvider(KEY_SAVED) { stateSaved(); android.os.Bundle() }
    }

    /** Adds [intent] after those already waiting; past [MAX_WAITING], the oldest goes. */
    fun offer(intent: Intent) {
        // A new key for each, never one the intent carries: another app could name a key whose chat it wants.
        keys[intent] = UUID.randomUUID().toString()
        keep((waiting.value + intent).takeLast(MAX_WAITING))
    }

    /** [intent]'s key while it waits: the same after a rotation and after the process died. */
    fun keyOf(intent: Intent): String? = keys[intent]

    /** What [handleEach] gives each intent's handling. */
    fun interface Turn {
        /**
         * The intents after this one may start: this one now only waits for its own work (a share's files, its new
         * chat), which mustn't hold up a notification tap or a shortcut behind it (#715). Until then, or until it
         * returns, they wait, so those that don't wait for anything are handled in the order they came.
         */
        fun letOthersGo()
    }

    /**
     * Hands each waiting intent to [handle], oldest first, as they come, until cancelled; each in a coroutine of its
     * own, started once [handle] of the one before let it go ([Turn.letOthersGo]) or returned. One is dropped only once
     * its [handle] has returned, that is once what it opens is on screen: cancelled while it waits for setup, for its
     * files to be copied or for its chat (the activity went), it stays for the next collector, which starts it again.
     */
    suspend fun handleEach(handle: suspend Turn.(Intent) -> Unit): Nothing = coroutineScope {
        // Each intent once per collector: the state flow gives the whole list again whenever one is added or dropped.
        val started = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Intent, Boolean>())
        var turn: Job = Job().apply { complete() }
        waiting.collect { intents ->
            started.retainAll { s -> intents.any { it === s } }
            intents.filter { it !in started }.forEach { intent ->
                started += intent
                val before = turn
                val mine = Job()
                turn = mine
                launch {
                    try {
                        before.join()
                        Turn { mine.complete() }.handle(intent)
                        keep(waiting.value.filterNot { it === intent })
                    } finally {
                        mine.complete()
                    }
                }
            }
        }
    }

    private fun keep(intents: List<Intent>) {
        waiting.value = intents
        listed.keys.filter { k -> intents.none { it === k } }.forEach { k -> listed.remove(k)?.let { files?.delete(it) } }
        keys.keys.retainAll { k -> intents.any { it === k } }
        // The saved state goes through Binder with the activity's: never a share's whole payload.
        state[KEY] = ArrayList(intents.map { saved(it) })
    }

    /** The records of intents no longer waiting go; those still waiting keep theirs. */
    internal fun stateSaved() {
        results?.keepOnly(keys.values.toSet())
    }

    /** [savedCopy] with [intent]'s key, naming the whole file list in [files] when the copy can't hold every file. */
    private fun saved(intent: Intent): Intent {
        val copy = savedCopy(intent)
        keys[intent]?.let { copy.putExtra(EXTRA_KEY, it) }
        return listName(intent, copy)?.let { copy.putExtra(WaitingShareFiles.EXTRA_LIST, it) } ?: copy
    }

    /** The name of share [intent]'s whole file list and text in [files], written once, when [copy] holds less; else null. */
    private fun listName(intent: Intent, copy: Intent): String? {
        // Only a share's files are read (as [savedCopy] does): another intent's extras are never unparcelled here.
        if (files == null || intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return null
        val streams = WaitingShareFiles.streams(intent)
        val clip = WaitingShareFiles.clipUris(intent)
        val text = WaitingShareFiles.text(intent, Intent.EXTRA_TEXT)?.takeIf { it.length > MAX_TEXT_CHARS }
        val whole = text == null && streams.size == WaitingShareFiles.streams(copy).size && clip.size == WaitingShareFiles.clipUris(copy).size
        return if (whole) null else listed[intent] ?: files.write(streams, clip, text)?.also { listed[intent] = it }
    }

    /**
     * The intents [saved] (what [keep] wrote under [KEY]) held, with their keys and whole file lists put back; lists
     * and records nothing waits for any more are deleted.
     *
     * MainActivity keeps launch extras out of its saved state ([withoutLaunchExtras]), so what is here is what [keep]
     * wrote before the process died, and each copy keeps its own key and list name: the replay finds its record in
     * [results] and its files under them (#696, #715). It is still read as if it could be anything: a value that
     * isn't a list of intents is nothing, at most [MAX_WAITING] are kept, each is cut down again by [savedCopy], and
     * only a key or list name of the form Locus writes is carried over.
     */
    private fun restored(saved: Any?): List<Intent> {
        val copies = (saved as? List<*>).orEmpty().filterIsInstance<Intent>().takeLast(MAX_WAITING).map { old ->
            val copy = savedCopy(old)
            old.getStringExtra(EXTRA_KEY)?.takeIf { WaitingShareFiles.NAME.matches(it) }?.let { keys[copy] = it }
            old.getStringExtra(WaitingShareFiles.EXTRA_LIST)?.takeIf { WaitingShareFiles.NAME.matches(it) }?.let { name ->
                files?.read(name)?.let { kept -> listed[WaitingShareFiles.restore(copy, kept)] = name }
            }
            copy
        }
        files?.keepOnly(listed.values.toSet())
        results?.keepOnly(keys.values.toSet())
        return copies
    }

    companion object {
        const val KEY = "dev.locus.waiting_intents"

        /** Where nothing is kept: written only to learn when the saved state is ([stateSaved]). */
        private const val KEY_SAVED = "dev.locus.waiting_intents_saved"

        /** The extra a saved copy keeps its intent's key in. */
        const val EXTRA_KEY = "dev.locus.extra.WAITING_INTENT_KEY"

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
            WaitingShareFiles.text(intent, Intent.EXTRA_SUBJECT)?.let { copy.putExtra(Intent.EXTRA_SUBJECT, it.take(MAX_SUBJECT_CHARS)) }
            WaitingShareFiles.text(intent, Intent.EXTRA_TEXT)?.let { copy.putExtra(Intent.EXTRA_TEXT, it.take(MAX_TEXT_CHARS)) }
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
class LaunchIntentsViewModel @Inject constructor(
    private val state: SavedStateHandle,
    @ApplicationContext context: Context,
    results: IntentResults,
) : ViewModel() {
    internal val pending = PendingIntents(state, WaitingShareFiles(File(context.noBackupFilesDir, "waiting-shares")), results)

    /**
     * Whether Locus was started from its icon and nothing else was opened since, so it may start in the last chat
     * (docs/design/app-start.md). Kept while the lock screen or loading is in front, also through a rotation.
     */
    internal val fromIcon: Boolean get() = state[KEY_FROM_ICON] ?: false

    /** MainActivity was started afresh with [intent]. */
    internal fun launched(intent: Intent) {
        state[KEY_FROM_ICON] = AppIntents.fromIcon(intent)
        pending.offer(LaunchActions.accepted(intent))
    }

    /** [intent] came while MainActivity was there already, maybe still on the lock screen: where it goes wins. */
    internal fun reopened(intent: Intent) {
        if (!AppIntents.fromIcon(intent)) state[KEY_FROM_ICON] = false
        pending.offer(LaunchActions.accepted(intent))
    }

    private companion object {
        const val KEY_FROM_ICON = "dev.locus.started_from_icon"
    }
}
