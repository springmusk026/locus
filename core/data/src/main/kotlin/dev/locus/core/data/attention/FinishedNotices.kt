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

    /** A chat's run ended; the tap opens [chatId]. */
    fun chat(context: Context, chatId: String, title: EngineText, text: EngineText) =
        post(context, finishedId(chatId), chatId, title, text)

    /** A job ended; the tap opens Locus. */
    fun job(context: Context, key: String, title: EngineText, text: EngineText) = post(context, jobId(key), null, title, text)

    /** Never throws: a notification that can't be posted must not fail what ended. */
    private fun post(context: Context, id: Int, chatId: String?, title: EngineText, text: EngineText) {
        runCatching { postNow(context, id, chatId, title, text) }
    }

    private fun postNow(context: Context, id: Int, chatId: String?, title: EngineText, text: EngineText) {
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
        val body = text.asString(context.resources)
        @Suppress("MissingPermission")
        manager.notify(
            id,
            NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_agent)
                .setContentTitle(title.asString(context.resources))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }
}
