package dev.locus.core.data.shortcuts

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.graphics.drawable.IconCompat
import dev.locus.core.data.R
import dev.locus.core.data.agent.OpenChatLink

/*
 * The parts every chat shortcut shares, dynamic or on the home screen: the intent (Locus's launch activity with the
 * chat's OpenChatLink, so it opens through the app lock and the chat's own lock like a notification does) and the
 * icon. ChatShortcuts adds the rest.
 */

/** Locus's launch intent, which every chat shortcut starts from; null if the launcher entry is missing. */
internal fun chatShortcutLaunch(context: Context): Intent? = context.packageManager.getLaunchIntentForPackage(context.packageName)

/** A shortcut to [conversationId] under [id], saying [label] (short and long), opening the chat from [launch]. */
internal fun chatShortcutBuilder(context: Context, launch: Intent, id: String, conversationId: String, label: String): ShortcutInfoCompat.Builder {
    val intent = OpenChatLink.attach(context, Intent(launch).setAction(Intent.ACTION_VIEW).setFlags(0), conversationId)
    return ShortcutInfoCompat.Builder(context, id).setShortLabel(label).setLongLabel(label).setIntent(intent)
}

/** The chat icon; the pinned-chat one for a chat pinned in Locus's list. */
internal fun chatShortcutIcon(context: Context, pinned: Boolean): IconCompat =
    IconCompat.createWithResource(context, if (pinned) R.drawable.ic_shortcut_pinned_chat else R.drawable.ic_shortcut_chat)
