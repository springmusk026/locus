package dev.locus.core.data.integrations

import dev.locus.core.browser.CodeRules
import dev.locus.core.data.attention.Attention
import dev.locus.core.data.attention.AttentionItem
import dev.locus.core.model.AppSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map

/**
 * The Telegram chat's task handed its browser to the user (docs/design/browser.md, "A sign-in code, typed in the chat").
 * Only Locus on the phone can go on from there: the bot says so once, and a code sent to it goes no further.
 */
internal object TelegramHandOver {
    private const val NEEDS_YOU = "Locus needs you in its browser. Open Locus on your phone to go on. Don't send a sign-in code here: type it in Locus."
    private const val NOT_TAKEN = "That looks like a code, so Locus didn't pass it on. Open Locus on your phone and type it there."
    const val QUEUED = "Added to the task that's running, but it waits for you in the browser. Open Locus on your phone to go on."

    /** Whether chat [chatId]'s browser waits for the user, from the one list of what waits. */
    fun waits(items: List<AttentionItem>, chatId: String?): Boolean = items.any { it.attention is Attention.HandOver && it.chatId == chatId }

    /** What the bot answers instead of passing [text] to the waiting task, or null when it may go. */
    fun refusal(text: String): String? = NOT_TAKEN.takeIf { CodeRules.looksLikeCode(text) }

    /** In remote mode, has the bot [say] so each time the Telegram chat's task starts to wait for the user in the browser. */
    suspend fun tell(items: Flow<List<AttentionItem>>, settings: Flow<AppSettings>, say: suspend (String) -> Unit) =
        starts(items, settings.map { s -> s.telegramRemote.takeIf { it.inbound }?.chatId }).collect { say(NEEDS_YOU) }

    /** Emits each time the remote chat ([chatId], null while remote mode is off) starts to wait. */
    internal fun starts(items: Flow<List<AttentionItem>>, chatId: Flow<String?>): Flow<Boolean> =
        combine(items, chatId, ::waits).distinctUntilChanged().filter { it }
}
