package dev.locus.core.data.attention

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.locus.core.data.R
import dev.locus.core.data.agent.NotificationIntents
import dev.locus.core.data.agent.OpenChatLink
import dev.locus.core.data.lock.LockedNotifications.privateWhenLocked
import dev.locus.core.linux.EngineText

/**
 * "Finished" and "failed" (docs/design/needs-you.md, "Finished"): a run or a job that ended while Locus wasn't on
 * screen. One per chat or job; a newer one replaces it, and opening the chat takes it down ([ChatPresence]).
 */
object FinishedNotices {
    private const val CHANNEL = "agent_finished"

    /** A chat's "finished" notification. */
    fun finishedId(chatId: String): Int = (chatId + "#finished").hashCode()

    /** A chat's "tap to continue" notification. */
    fun continueId(chatId: String): Int = (chatId + "#continue").hashCode()

    /** A job's (an install, a download, Linux): [key] names it, so two downloads don't replace each other. */
    fun jobId(key: String): Int = ("job:$key").hashCode()

    /**
     * What [chatId]'s notice says (docs/design/app-lock.md): a locked chat, or any while the lock isn't read yet,
     * says only that it has news, never its title, agent or reply.
     */
    internal fun shown(chatId: String, title: EngineText, text: EngineText, lock: AskLock): Pair<EngineText, EngineText> =
        if (lock.locked(chatId)) EngineText.Res(R.string.data_lock_public_title) to EngineText.Res(R.string.data_lock_chat_finished) else title to text

    /** A chat's run ended; the tap opens [chatId]. */
    internal fun chat(context: Context, chatId: String, title: EngineText, text: EngineText, lock: AskLock) {
        val (t, x) = shown(chatId, title, text, lock)
        post(context, Notice(finishedId(chatId), chatId, t, x), lock)
    }

    /** A job ended; the tap opens Locus. */
    internal fun job(context: Context, key: String, title: EngineText, text: EngineText, lock: AskLock) =
        post(context, Notice(jobId(key), null, title, text), lock)

    private class Notice(val id: Int, val chatId: String?, val title: EngineText, val text: EngineText)

    /** Never throws: a notification that can't be posted must not fail what ended. */
    private fun post(context: Context, notice: Notice, lock: AskLock) {
        runCatching { postNow(context, notice, lock) }
    }

    private fun postNow(context: Context, notice: Notice, lock: AskLock) {
        val id = notice.id
        val chatId = notice.chatId
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.data_notif_channel_finished), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.data_notif_channel_finished_description)
            },
        )
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            if (chatId != null) OpenChatLink.attach(context, NotificationIntents.forActivity(it, "finished", chatId), chatId)
            PendingIntent.getActivity(context, id, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val body = notice.text.asString(context.resources)
        @Suppress("MissingPermission")
        manager.notify(
            id,
            NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_agent)
                .setContentTitle(notice.title.asString(context.resources))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(open)
                .setAutoCancel(true)
                .privateWhenLocked(context, lock.privacy, CHANNEL)
                .build(),
        )
    }
}
