package dev.locus.core.data.attention

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import dev.locus.core.data.R
import dev.locus.core.data.agent.NotificationIntents
import dev.locus.core.data.agent.OpenChatLink
import dev.locus.core.data.lock.LockedNotifications.privateWhenLocked
import dev.locus.core.linux.EngineText
import dev.locus.core.model.PlainMarkdown
import dev.locus.core.model.TaskOutcome

/**
 * "Finished" and "failed" (docs/design/needs-you.md, "Finished"): a run or a job that ended while Locus wasn't on
 * screen. One per chat or job; a newer one replaces it, and opening the chat takes it down ([ChatPresence]). A reply's
 * words are plain text ([PlainMarkdown]) in a message from who wrote it, which a watch or glasses can read out, with Reply
 * ([FinishedReplyReceiver]).
 */
object FinishedNotices {
    private const val CHANNEL = "agent_finished"

    /** A chat's "finished" notification. */
    fun finishedId(chatId: String): Int = (chatId + "#finished").hashCode()

    /** A chat's "tap to continue" notification. */
    fun continueId(chatId: String): Int = (chatId + "#continue").hashCode()

    /** A job's (an install, a download, Linux): [key] names it, so two downloads don't replace each other. */
    fun jobId(key: String): Int = ("job:$key").hashCode()

    /**
     * What [chatId]'s notice says (docs/design/app-lock.md): a locked chat, or any while the lock isn't read yet,
     * says only that it has news, never its title, agent or reply.
     */
    internal fun shown(chatId: String, end: EndNotice, lock: AskLock): EndNotice =
        if (lock.locked(chatId)) EndNotice(EngineText.Res(R.string.data_lock_public_title), EngineText.Res(R.string.data_lock_chat_finished)) else end

    /** [reply]'s words for a notice, as plain text; null when it has none. */
    internal fun words(reply: String?): EngineText? = reply?.let { PlainMarkdown.of(it, REPLY_CHARS) }?.takeIf { it.isNotEmpty() }?.let(EngineText::Plain)

    /** A chat's run ended; the tap opens [chatId]. An agent's words come as a message from it, with Reply where it may be offered. */
    internal fun chat(context: Context, chatId: String, end: EndNotice, lock: AskLock) = quietly {
        val shown = shown(chatId, end, lock)
        val builder = builder(context, finishedId(chatId), chatId, shown, lock)
        shown.from?.let { from ->
            val resources = context.resources
            builder.setStyle(conversation(context).addMessage(shown.text.asString(resources), System.currentTimeMillis(), sender(chatId, from.asString(resources))))
            AttentionActions(context).finishedReply(chatId, lock)?.let(builder::addAction)
        }
        notify(context, finishedId(chatId), builder)
    }

    /**
     * [text] went to [chatId] from its notification: it's added under the message it answers, without a sound, which also
     * ends Reply's spinner. The notice stays until the run's own replaces it or the chat opens.
     */
    internal fun replied(context: Context, chatId: String, text: String, lock: AskLock) = quietly {
        // The chat may have been opened, and its notice taken down, while the reply was on its way.
        if (ChatPresence.onScreen(chatId)) return@quietly
        val id = finishedId(chatId)
        val sent = EndNotice(EngineText.Res(R.string.data_lock_public_title), EngineText.Plain(text), from = EngineText.Res(R.string.data_notif_you))
        val shown = shown(chatId, sent, lock)
        val builder = builder(context, id, chatId, shown, lock).setSilent(true)
        if (shown.from != null) {
            val before = NotificationManagerCompat.from(context).activeNotifications.firstOrNull { it.id == id && it.tag == null }
                ?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it.notification) }
            val style = conversation(context)
            before?.messages?.forEach(style::addMessage)
            builder.setStyle(style.addMessage(text, System.currentTimeMillis(), null as Person?))
        }
        notify(context, id, builder)
    }

    /** A reply to [chatId] from its notification didn't go (the phone or the chat is locked, or the chat is gone): it says so. */
    internal fun notSent(context: Context, chatId: String, lock: AskLock) = quietly {
        val end = EndNotice(EngineText.Res(R.string.data_notif_reply_not_sent), EngineText.Res(R.string.data_notif_reply_not_sent_text))
        notify(context, finishedId(chatId), builder(context, finishedId(chatId), chatId, end, lock))
    }

    /** A job ended; the tap opens Locus. */
    internal fun job(context: Context, key: String, title: EngineText, text: EngineText, lock: AskLock) = quietly {
        notify(context, jobId(key), builder(context, jobId(key), null, EndNotice(title, text), lock))
    }

    private fun builder(context: Context, id: Int, chatId: String?, notice: EndNotice, lock: AskLock): NotificationCompat.Builder {
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            if (chatId != null) OpenChatLink.attach(context, NotificationIntents.forActivity(it, "finished", chatId), chatId)
            PendingIntent.getActivity(context, id, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val body = notice.text.asString(context.resources)
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_agent)
            .setContentTitle(notice.title.asString(context.resources))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setAutoCancel(true)
            .privateWhenLocked(context, lock.privacy, CHANNEL)
    }

    private fun notify(context: Context, id: Int, builder: NotificationCompat.Builder) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.data_notif_channel_finished), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.data_notif_channel_finished_description)
            },
        )
        @Suppress("MissingPermission")
        manager.notify(id, builder.build())
    }

    /** A reply is shown up to here: enough to answer it from the shade; the chat has the rest. */
    private const val REPLY_CHARS = 600
}

/**
 * What a chat's "finished" says. [from]: [text] is this sender's own words (Locus's or a coding agent's reply), so it's
 * posted as a message from them; null for anything Locus says about the run (it failed, tap to see it).
 */
internal data class EndNotice(val title: EngineText, val text: EngineText, val from: EngineText? = null)

/**
 * What the end of a run the user started says. [researchGoal] is a research run's, which is the user's own words, so its
 * notice stays one about the run; any other run that finished shows its [reply] as Locus's message. Worded in the app's
 * language when posted (docs/design/localization.md, "Notifications").
 */
internal fun runEndNotice(outcome: TaskOutcome, researchGoal: String?, reply: String?): EndNotice {
    val done = outcome == TaskOutcome.DONE
    val title = when {
        researchGoal == null -> if (done) R.string.data_notif_run_done else R.string.data_notif_run_failed
        done -> R.string.data_notif_research_done
        outcome == TaskOutcome.BUDGET -> R.string.data_notif_research_budget
        else -> R.string.data_notif_research_failed
    }
    val words = FinishedNotices.words(researchGoal ?: reply?.takeIf { done })
    val message = researchGoal == null && words != null
    return EndNotice(
        EngineText.Res(title),
        words ?: EngineText.Res(if (done) R.string.data_notif_finished_open else R.string.data_notif_failed_open),
        from = if (message) EngineText.Res(R.string.data_lock_public_title) else null,
    )
}

/** Never throws: a notification that can't be posted must not fail what ended. */
private inline fun quietly(post: () -> Unit) {
    runCatching(post)
}

private fun conversation(context: Context) = NotificationCompat.MessagingStyle(Person.Builder().setName(context.getString(R.string.data_notif_you)).build())

private fun sender(chatId: String, name: String): Person = Person.Builder().setName(name).setKey(chatId).setBot(true).build()
