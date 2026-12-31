package dev.locus.core.data.backup

import dev.locus.core.data.agent.OpenChatLink
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.locus.core.data.R
import dev.locus.core.data.attention.NoticeLook
import dev.locus.core.data.attention.look
import dev.locus.core.model.AutoBackupOutcome

/**
 * The one notification automatic backups post, and only when one fails: what went wrong, and a tap
 * that opens Locus. A backup that works takes it back. Never throws.
 */
internal class AutoBackupNotifier(private val context: Context) : AutoBackupAlerts {
    override fun failed(outcome: AutoBackupOutcome, message: String?) {
        runCatching { post(outcome) }
    }

    override fun clear() {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) }
    }

    private fun post(outcome: AutoBackupOutcome) {
        val manager = NotificationManagerCompat.from(context)
        // False without POST_NOTIFICATIONS (Android 13+) or with Locus's notifications turned off.
        if (!manager.areNotificationsEnabled()) return
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.data_notif_channel_backups), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.data_notif_channel_backups_description)
            },
        )
        val text = when (outcome) {
            AutoBackupOutcome.FolderLost -> context.getString(R.string.data_auto_backup_folder_lost)
            AutoBackupOutcome.KeyLost -> context.getString(R.string.data_auto_backup_key_lost)
            AutoBackupOutcome.PasswordNeeded -> context.getString(R.string.data_auto_backup_password_needed)
            AutoBackupOutcome.KeyUnavailable -> context.getString(R.string.data_auto_backup_key_unavailable)
            AutoBackupOutcome.OutOfTime -> context.getString(R.string.data_auto_backup_out_of_time)
            // Only localized text here; the system's own detail (often English) is in Settings.
            AutoBackupOutcome.Failed, AutoBackupOutcome.Success -> context.getString(R.string.data_auto_backup_failed_text)
        }
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, NOTIFICATION_ID, OpenChatLink.markHome(it), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        @Suppress("MissingPermission")
        manager.notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(context, CHANNEL)
                .look(context, NoticeLook.FAILED)
                .setContentTitle(context.getString(R.string.data_auto_backup_failed_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }

    private companion object {
        const val CHANNEL = "backups"
        const val NOTIFICATION_ID = 0x6c62_6b70
    }
}
