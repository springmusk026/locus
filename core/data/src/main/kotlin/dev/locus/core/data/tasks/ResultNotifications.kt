package dev.locus.core.data.tasks

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.os.bundleOf
import dev.locus.core.data.R
import dev.locus.core.data.agent.OpenChatLink
import dev.locus.core.data.attention.NoticeLook
import dev.locus.core.data.attention.look
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.LockedNotifications
import dev.locus.core.data.lock.LockedNotifications.privateWhenLocked
import dev.locus.core.linux.EngineText
import dev.locus.core.model.AppLockSettings
import dev.locus.core.model.PlainMarkdown
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** The notification that tells how a run without the user ended: a scheduled task's, or a follow-up's. */
internal class ResultNotifications(private val context: Context, private val appLock: AppLock) {
    /**
     * The lock as it is when a result is posted: the result's notification hides a locked chat's text (docs/design/app-lock.md),
     * also of one locked while its run went on. As stored, not as the lock's status last saw it, so a chat locked a moment ago is
     * hidden too; settings that can't be read count as locked for [chats]. A stopped worker still posts, so it reads them too.
     */
    suspend fun lockNow(chats: List<String>): AppLockSettings = withContext(NonCancellable) {
        runCatching { appLock.storedSettings() }.getOrElse { AppLockSettings(enabled = true, lockedChats = chats.toSet()) }
    }

    /** [quiet]: the chat is muted, so it comes without a sound. */
    fun post(link: TaskResultLink, title: EngineText, text: String, lock: AppLockSettings, quiet: Boolean = false) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.data_notif_channel_tasks), NotificationManager.IMPORTANCE_DEFAULT))
        // The launcher intent of whichever build this is (dev.locus or dev.locus.debug), carrying the chat
        // as OpenChatLink extras that MainActivity checks against its token and opens.
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            OpenChatLink.attach(context, it, link.chatId)
            PendingIntent.getActivity(context, link.requestCode, it, link.flags)
        }
        // A locked run's answer stays in its chat; the task's own title isn't the chat's content.
        val locked = link.chatId in lock.lockedChats
        val shown = if (locked) LockedNotifications.lockedChatText(context) else resultText(context, text)
        @Suppress("MissingPermission")
        manager.notify(
            link.notificationId,
            NotificationCompat.Builder(context, CHANNEL)
                .look(context, if (locked) NoticeLook.LOCUS else lookOf(title))
                .setContentTitle(title.asString(context.resources))
                .setContentText(shown.lineSequence().firstOrNull { it.isNotBlank() }?.take(LINE_CHARS))
                .setStyle(NotificationCompat.BigTextStyle().bigText(shown))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setSilent(quiet)
                .addExtras(bundleOf(AndroidTaskResultNotices.EXTRA_CHAT to link.chatId))
                .privateWhenLocked(context, lock, CHANNEL)
                .build(),
        )
    }

    companion object {
        /** A result's [text] as its notification shows it: plain, or "tap to see it" when it has no words (only a picture). */
        internal fun resultText(context: Context, text: String): String =
            PlainMarkdown.of(text, RESULT_CHARS).ifEmpty { context.getString(R.string.data_notif_finished_open) }

        private const val CHANNEL = "task_results"
        private const val RESULT_CHARS = 1500
        private const val LINE_CHARS = 120
    }
}

/**
 * How a task's result notification opens the chat its run happened in. One notification per task
 * (a newer run replaces the older one), and one PendingIntent per task: the request code comes from
 * the task id, so two tasks' notifications never share an intent and each opens its own chat.
 * [FLAG_UPDATE_CURRENT][PendingIntent.FLAG_UPDATE_CURRENT] puts the newest run's chat on that intent;
 * it is immutable, as Android 12+ requires.
 */
internal data class TaskResultLink(val taskId: String, val chatId: String) {
    val requestCode: Int get() = "task-result:$taskId".hashCode()
    val notificationId: Int get() = "task-notification:$taskId".hashCode()
    val flags: Int get() = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
}
