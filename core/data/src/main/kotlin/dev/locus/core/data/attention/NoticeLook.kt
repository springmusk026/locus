package dev.locus.core.data.attention

import android.app.Notification
import android.content.Context
import androidx.annotation.ColorRes
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.locus.core.data.R

/**
 * What a notification is about, as its colour (docs/design/needs-you.md, "How notifications look"): Android draws the icon's
 * circle and the buttons in it. Colour is a state, as in the app: amber waits for the user, green is done, red failed, and
 * anything else has Locus's own. Always said in the title too. Never colorized: Android refuses a colorized Live Update.
 */
enum class NoticeLook(@param:ColorRes internal val color: Int) {
    LOCUS(R.color.data_notice_locus),
    WAITING(R.color.data_notice_waiting),
    DONE(R.color.data_notice_done),
    FAILED(R.color.data_notice_failed),
}

/**
 * Locus's icon in [look]'s colour, for the phone's light or dark mode. A phone that hides what's sensitive on its lock screen
 * would keep the colour, which says how it went: there it shows [publicNotice].
 */
internal fun NotificationCompat.Builder.look(context: Context, look: NoticeLook = NoticeLook.LOCUS): NotificationCompat.Builder {
    setSmallIcon(R.drawable.ic_stat_agent).setColor(ContextCompat.getColor(context, look.color))
    return if (look == NoticeLook.LOCUS) this else setPublicVersion(publicNotice(context, NotificationCompat.getChannelId(build()).orEmpty()))
}

/** What a lock screen shows in place of a notice on [channel]: that Locus has something, in its own colour. */
internal fun publicNotice(context: Context, channel: String): Notification = NotificationCompat.Builder(context, channel)
    .look(context)
    .setContentTitle(context.getString(R.string.data_lock_public_title))
    .setContentText(context.getString(R.string.data_lock_public_text))
    .build()
