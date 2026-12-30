package dev.locus.core.data.attention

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

/** Locus's icon in [look]'s colour, for the phone's light or dark mode. */
internal fun NotificationCompat.Builder.look(context: Context, look: NoticeLook = NoticeLook.LOCUS): NotificationCompat.Builder =
    setSmallIcon(R.drawable.ic_stat_agent).setColor(ContextCompat.getColor(context, look.color))
