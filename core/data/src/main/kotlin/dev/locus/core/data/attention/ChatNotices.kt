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

    companion object {
        /** On the phone: cancels each chat's notices; never throws, a notification can't fail a delete. */
        fun of(context: Context): ChatNotices = ChatNotices { ids ->
            runCatching {
                val manager = NotificationManagerCompat.from(context)
                ids.forEach { id -> noticeIds(id).forEach(manager::cancel) }
            }
        }

        /** The notification ids [chatId] may have up outside the "needs you" list. Pure. */
        fun noticeIds(chatId: String): List<Int> = listOf(FinishedNotices.finishedId(chatId), FinishedNotices.continueId(chatId))
    }
}
