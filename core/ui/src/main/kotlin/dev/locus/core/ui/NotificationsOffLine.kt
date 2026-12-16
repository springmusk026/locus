package dev.locus.core.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.locus.core.designsystem.WrappingStatusLine
import dev.locus.core.designsystem.Tone

/** Whether Locus may post notifications, as [NotificationsOffLine] reads it; set in screenshots, null: ask Android. */
val LocalNotificationsEnabled = staticCompositionLocalOf<Boolean?> { null }

/** Shows what's under [content] as if notifications were [enabled] (screenshots). */
@Composable
fun ProvideNotificationsEnabled(enabled: Boolean, content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalNotificationsEnabled provides enabled, content = content)

/**
 * "Notifications are off: you won't hear about approvals." with Turn on, which opens Android's notification
 * settings for Locus (docs/design/needs-you.md, "Notifications"). Shown only while they're off: on an approval or
 * permission card, and in Needs you, where the next one would otherwise go unnoticed. Read again on every resume,
 * so coming back from the settings takes it away.
 */
@Composable
fun NotificationsOffLine(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val forced = LocalNotificationsEnabled.current
    var enabled by remember { mutableStateOf(forced ?: NotificationManagerCompat.from(context).areNotificationsEnabled()) }
    LifecycleResumeEffect(forced) {
        enabled = forced ?: NotificationManagerCompat.from(context).areNotificationsEnabled()
        onPauseOrDispose {}
    }
    if (enabled) return
    val turnOn = @Composable {
        TextButton(
            onClick = {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(intent) }
            },
        ) { Text(stringResource(R.string.ui_notifications_turn_on)) }
    }
    // At a large font the line takes the whole width and Turn on goes under it.
    if (largeFont()) {
        Column(modifier) {
            WrappingStatusLine(stringResource(R.string.ui_notifications_off), Tone.Caution, maxLines = 4)
            turnOn()
        }
    } else {
        Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            WrappingStatusLine(stringResource(R.string.ui_notifications_off), Tone.Caution, Modifier.weight(1f), maxLines = 4)
            turnOn()
        }
    }
}
