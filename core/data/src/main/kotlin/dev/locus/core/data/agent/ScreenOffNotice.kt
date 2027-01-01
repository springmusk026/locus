package dev.locus.core.data.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dagger.hilt.android.AndroidEntryPoint
import dev.locus.core.data.R
import dev.locus.core.data.attention.AskButton
import dev.locus.core.data.attention.NoticeLook
import dev.locus.core.data.attention.look
import dev.locus.core.data.lock.LockedNotifications.privateWhenLocked
import dev.locus.core.model.AppLockSettings
import javax.inject.Inject

/**
 * "Screen-off time used up" (docs/design/stay-awake.md): the one notification that says a run may stand still until the
 * screen is on, with Keep going where the user can change that. It names no chat, so a locked chat needs no other words.
 */
internal object ScreenOffNotice {
    /** "Waiting to continue": for a run that can't go on by itself, shared with [AgentService.postTapToContinue]. */
    const val CHANNEL = "agent_continue"
    val ID = "screen-off-time".hashCode()

    /** This process posted it, so it isn't one a dead process left. */
    @Volatile internal var posted = false

    /** [alert]: with the channel's sound; otherwise it only comes back. */
    fun post(context: Context, stop: WakeStop, lock: AppLockSettings, open: PendingIntent?, alert: Boolean) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        ensureChannel(context)
        val offers = stop == WakeStop.LIMIT && AskButton.KEEP_GOING.offered(lock, Build.VERSION.SDK_INT)
        val text = context.getString(if (offers) R.string.data_notif_screen_off_keep_going else stop.text)
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .look(context, NoticeLook.WAITING)
            .setContentTitle(context.getString(R.string.data_notif_wake_budget_spent))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setSilent(!alert)
            .privateWhenLocked(context, lock, CHANNEL)
        if (offers) builder.addAction(keepGoing(context, lock))
        posted = true
        @Suppress("MissingPermission")
        manager.notify(ID, builder.build())
    }

    /** At app start: takes down the one a process that died left, whose run is gone too. */
    fun cancelLeftOver(context: Context) {
        if (!posted) NotificationManagerCompat.from(context).cancel(ID)
    }

    /** Takes it down; whether it was still up, so neither closed nor tapped. */
    fun cancel(context: Context): Boolean {
        val manager = NotificationManagerCompat.from(context)
        val up = runCatching { manager.activeNotifications.any { it.id == ID && it.tag == null } }.getOrDefault(false)
        manager.cancel(ID)
        return up
    }

    fun ensureChannel(context: Context) = context.getSystemService(NotificationManager::class.java).createNotificationChannel(
        NotificationChannel(CHANNEL, context.getString(R.string.data_notif_channel_continue), NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = context.getString(R.string.data_notif_channel_continue_description)
        },
    )

    private fun keepGoing(context: Context, lock: AppLockSettings): NotificationCompat.Action {
        val intent = Intent(context, KeepGoingReceiver::class.java)
        val pending = PendingIntent.getBroadcast(context, ID, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Action.Builder(0, context.getString(R.string.data_notif_action_keep_going), pending)
            .setAuthenticationRequired(AskButton.KEEP_GOING.unlock(lock))
            .build()
    }
}

/** Keep going on [ScreenOffNotice]. It allows nothing but battery use, so it works from the lock screen. */
@AndroidEntryPoint
class KeepGoingReceiver : BroadcastReceiver() {
    @Inject lateinit var runner: AgentRunner

    override fun onReceive(context: Context, intent: Intent) {
        // Taken down first: going on may end in another notice at once (the phone got hot meanwhile), which stays.
        ScreenOffNotice.cancel(context)
        runner.wakeNotices.keepGoing()
    }
}
