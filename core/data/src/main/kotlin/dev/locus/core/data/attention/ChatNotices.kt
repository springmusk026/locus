package dev.locus.core.data.attention

import android.content.Context
import androidx.core.app.NotificationManagerCompat

/**
 * Takes down what Locus posted about chats that are gone (a delete from the chat list): their "finished" and
 * "tap to continue" notifications. Approvals and questions need nothing here: they leave [AttentionList] once the
 * chat's run or agent is stopped, and their notifications go with them.
 */
fun interface ChatNotices {
    fun clear(chatIds: Collection<String>)

    /** Takes down only what [chatId]'s last run said: the chat was just locked, and its notice shows its words. */
    fun clearFinished(chatId: String) = clear(listOf(chatId))

    companion object {
        /** On the phone: cancels each chat's notices; never throws, a notification can't fail a delete. */
        fun of(context: Context): ChatNotices = object : ChatNotices {
            override fun clear(chatIds: Collection<String>) = cancel(chatIds.flatMap(::noticeIds))

            override fun clearFinished(chatId: String) = cancel(listOf(FinishedNotices.finishedId(chatId)))

            private fun cancel(ids: List<Int>) {
                runCatching { NotificationManagerCompat.from(context).let { manager -> ids.forEach(manager::cancel) } }
            }
        }

        /** The notification ids [chatId] may have up outside the "needs you" list. Pure. */
        fun noticeIds(chatId: String): List<Int> = listOf(FinishedNotices.finishedId(chatId), FinishedNotices.continueId(chatId))
    }
}
