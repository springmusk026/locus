package dev.locus.feature.chat

import dev.locus.core.data.repository.ChatDrafts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * A chat's composer draft (#319), the same in every chat: kept in memory at once, so the chat list shows it, and
 * written after typing pauses for [delayMs], so it survives the process being killed; [flush] writes the last
 * keystrokes when the chat is left. [onDisk] false keeps it in memory only (a temporary chat). Null [drafts]
 * keeps nothing (tests).
 */
internal class DraftKeeper(
    private val scope: CoroutineScope,
    private val drafts: ChatDrafts?,
    private val chatId: String,
    private val delayMs: Long = DRAFT_WRITE_DELAY_MS,
) {
    @Volatile var onDisk: Boolean = true
    private var last: String? = null
    private var write: Job? = null

    /** The text left unsent in this chat's composer last time, or null. */
    val saved: String? get() = drafts?.get(chatId)

    /** The composer's unsent text changed to [text]; blank drops it. */
    fun set(text: String) {
        val drafts = drafts ?: return
        if (text == last) return
        last = text
        drafts.set(chatId, text, inMemory = true)
        write?.cancel()
        write = scope.launch {
            delay(delayMs)
            drafts.set(chatId, text, inMemory = !onDisk)
        }
    }

    /** The draft is now [text], written at once, and this keeper stops writing what it had (sent, or handed to another chat). */
    fun replace(text: String) {
        write?.cancel()
        last = null
        drafts?.set(chatId, text)
    }

    /** Stops writing what this keeper had: the saved draft changed under it (a draft moved here). */
    fun forget() {
        write?.cancel()
        last = null
    }

    /** Writes the last keystrokes now, whatever the pause was waiting for. */
    fun flush() {
        write?.cancel()
        last?.let { drafts?.set(chatId, it, inMemory = !onDisk) }
    }

    private companion object {
        const val DRAFT_WRITE_DELAY_MS = 500L
    }
}
