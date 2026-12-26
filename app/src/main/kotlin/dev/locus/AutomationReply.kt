package dev.locus

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import dev.locus.core.data.automation.AutomationContract
import dev.locus.core.data.automation.AutomationResult

/** Where the result goes: the caller's own PendingIntent, else a broadcast to the package Android named, else nowhere. */
internal class AutomationReply(private val pendingIntent: PendingIntent?, private val broadcastTo: String?) {
    /** Whether the request's answer leaves Locus. */
    val goesOut: Boolean get() = pendingIntent != null || broadcastTo != null

    fun send(context: Context, result: AutomationResult) {
        val fill = Intent(AutomationContract.ACTION_RESULT)
            .putExtra(AutomationContract.EXTRA_STATUS, result.status.wire)
            .apply {
                result.text?.let { putExtra(AutomationContract.EXTRA_RESULT, it.take(AutomationContract.MAX_RESULT_CHARS)) }
                result.error?.let { putExtra(AutomationContract.EXTRA_ERROR, it.take(2_000)) }
                result.chatId?.let { putExtra(AutomationContract.EXTRA_CHAT_ID, it) }
                result.requestId?.let { putExtra(AutomationContract.EXTRA_REQUEST_ID, it) }
            }
        try {
            when {
                pendingIntent != null -> {
                    // Never lends Locus's right to start activities from the background to the caller's intent.
                    val options = if (Build.VERSION.SDK_INT >= 34) {
                        ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_DENIED).toBundle()
                    } else {
                        null
                    }
                    pendingIntent.send(context, 0, fill, null, null, null, options)
                }
                broadcastTo != null -> context.sendBroadcast(fill.setPackage(broadcastTo))
            }
        } catch (_: Exception) {
            // The caller went away or cancelled its PendingIntent: nothing more to do.
        }
    }
}
