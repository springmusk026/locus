package dev.locus.widget

import android.content.Context
import android.content.Intent
import dev.locus.LaunchActions
import dev.locus.MainActivity
import dev.locus.core.data.agent.OpenChatLink

/**
 * Where the Needs you widget's taps go (docs/design/needs-you.md, "The widget"). Each opens MainActivity, so the app
 * lock asks first, and a locked chat's own gate asks again when it opens. Nothing is answered from the widget.
 */
internal object NeedsYouIntents {
    /** Home, where Needs you is: the header, and the whole widget when it has no rows. */
    fun needsYou(context: Context): Intent = Intent(context, MainActivity::class.java)
        .setAction(LaunchActions.NEEDS_YOU)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    /**
     * A row: its chat (through [OpenChatLink]'s token, as notifications do), where the approval, question or result
     * is; Needs you for a proposal ([chatId] null), approved on its card there, as its notification does.
     */
    fun item(context: Context, chatId: String?): Intent {
        if (chatId == null) return needsYou(context)
        val intent = Intent(context, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return OpenChatLink.attach(context, intent, chatId)
    }
}
