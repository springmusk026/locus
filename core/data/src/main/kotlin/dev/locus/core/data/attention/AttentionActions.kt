package dev.locus.core.data.attention

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.net.toUri
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.answerableOutside
import dev.locus.core.data.acp.asked
import dev.locus.core.data.acp.saidInWords
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.data.R
import dev.locus.core.data.agent.AgentService
import dev.locus.core.data.agent.ApprovalReceiver
import dev.locus.core.data.agent.BudgetReceiver
import dev.locus.core.data.agent.NotificationIntents
import dev.locus.core.data.agent.OpenChatLink
import dev.locus.core.data.agent.QuestionIntents
import dev.locus.core.data.agent.QuestionReceiver
import dev.locus.core.data.agent.questionButtons
import dev.locus.core.data.agent.allOptionsAsButtons
import dev.locus.core.model.AppLockSettings

/**
 * The buttons on Locus's "needs you" notifications and the Live Update (docs/design/needs-you.md), and the tap that
 * opens a chat. Allow, Continue and an agent's answers need the phone unlocked; with Lock Locus on every action does
 * ([AskButton]). Their receivers check that again when the answer arrives ([NotificationAnswerGate]). A coding agent's "always" options are never offered here: they change what the agent
 * may do from now on, so they stay in the chat.
 */
internal class AttentionActions(private val context: Context) {

    /**
     * Deny, then Allow for Locus's approval [callId] (its key, [ApprovalRequest.key]); Allow needs the phone unlocked, so it is offered only on
     * Android 12+, and not with Lock Locus on. [allow]: the notification shows all of it ([mayAllow]); without, Deny alone.
     */
    fun approval(callId: String, lock: AppLockSettings, allow: Boolean): List<NotificationCompat.Action> {
        fun action(approve: Boolean, label: String) = NotificationCompat.Action.Builder(
            0,
            label,
            PendingIntent.getBroadcast(
                context,
                (callId + approve).hashCode(),
                Intent(context, ApprovalReceiver::class.java).setData(NotificationIntents.data("approval", callId, approve.toString()))
                    .putExtra(AgentService.EXTRA_CALL_ID, callId).putExtra(AgentService.EXTRA_APPROVE, approve),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        ).setAuthenticationRequired(AskButton.approval(approve).unlock(lock)).build()
        return allowDeny(lock, allow) { approve, label -> action(approve, label) }
    }

    /** Stop, then Continue for a task paused at its budget; Continue spends more, so it needs the phone unlocked (and isn't offered with Lock Locus on). */
    fun budget(conversationId: String, lock: AppLockSettings): List<NotificationCompat.Action> {
        fun action(continueTask: Boolean, label: String) = NotificationCompat.Action.Builder(
            0,
            label,
            PendingIntent.getBroadcast(
                context,
                (conversationId + "#budget" + continueTask).hashCode(),
                Intent(context, BudgetReceiver::class.java).setData(NotificationIntents.data("budget", conversationId, continueTask.toString()))
                    .putExtra(AgentService.EXTRA_CHAT_ID, conversationId).putExtra(AgentService.EXTRA_CONTINUE, continueTask),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        ).setAuthenticationRequired(AskButton.budget(continueTask).unlock(lock)).build()
        return listOf(false to context.getString(R.string.data_notif_action_stop), true to context.getString(R.string.data_notif_action_continue))
            .filter { (continueTask, _) -> AskButton.budget(continueTask).offered(lock, Build.VERSION.SDK_INT) }
            .map { (continueTask, label) -> action(continueTask, label) }
    }

    /**
     * Locus's question: its option buttons ([questionButtons]) and, unless every option is a button, Reply. Answering
     * doesn't need the phone unlocked: it isn't a permission, and the agent still asks before any action that does.
     */
    fun question(question: UserQuestion, lock: AppLockSettings): List<NotificationCompat.Action> {
        val actions = mutableListOf<NotificationCompat.Action>()
        question.options.take(questionButtons(question)).forEachIndexed { i, option ->
            val intent = Intent(context, QuestionReceiver::class.java).setData(NotificationIntents.data(QuestionIntents.OPTION, question.key, i.toString()))
            val pending = PendingIntent.getBroadcast(context, (question.key + "#" + i).hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            actions += NotificationCompat.Action.Builder(0, option.take(LABEL_CHARS), pending).setAuthenticationRequired(AskButton.LOCUS_ANSWER.unlock(lock)).build()
        }
        if (!allOptionsAsButtons(question)) {
            val intent = Intent(context, QuestionReceiver::class.java).setData(NotificationIntents.data(QuestionIntents.REPLY, question.key))
            actions += reply(intent, (question.key + "#reply").hashCode(), AskButton.LOCUS_ANSWER.unlock(lock))
        }
        return actions
    }

    /** Whether [request] can be allowed from a notification: a plain ask its summary says whole ([answerableOutside]), on the one line a pop-up has. */
    fun mayAllow(request: ApprovalRequest): Boolean = request.answerableOutside && NotificationLine.holds(context, request.summary)

    /** The same for a coding agent's request: everything it asks is in the words shown ([saidInWords]), and the reviewer didn't flag it. */
    fun mayAllow(ask: Attention.AgentPermission): Boolean = !ask.permission.flagged && ask.permission.call.let { it.saidInWords && NotificationLine.holds(context, it.asked()) }

    /** Deny, then Allow (once) for a coding agent's permission request; a request without one of them leaves it off, and Allow only where [mayAllow]. */
    fun agentPermission(ask: Attention.AgentPermission, lock: AppLockSettings): List<NotificationCompat.Action> =
        allowDeny(lock, mayAllow(ask)) { approve, label ->
            val option = (if (approve) ask.allowOnce else ask.rejectOnce) ?: return@allowDeny null
            val data = NotificationIntents.data(AgentAskIntents.PERMISSION, ask.chatId, ask.permission.id.toString(), option)
            val intent = Intent(context, AgentAskReceiver::class.java).setData(data)
            NotificationCompat.Action.Builder(0, label, PendingIntent.getBroadcast(context, data.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                .setAuthenticationRequired(AskButton.approval(approve).unlock(lock))
                .build()
        }

    /**
     * A coding agent's question: its choices as buttons and Reply, as [QuestionReplies] allows. Each needs the phone
     * unlocked (the agent acts on the answer at once), so below Android 12, or with Lock Locus on, there are none and the
     * tap opens the chat.
     */
    fun agentQuestion(ask: Attention.AgentQuestion, replies: QuestionReplies, lock: AppLockSettings): List<NotificationCompat.Action> {
        val actions = mutableListOf<NotificationCompat.Action>()
        if (!AskButton.AGENT_ANSWER.offered(lock, Build.VERSION.SDK_INT)) return actions
        val unlock = AskButton.AGENT_ANSWER.unlock(lock)
        val qid = ask.question.id.toString()
        replies.choice?.options?.take(replies.buttons)?.forEachIndexed { i, option ->
            val data = NotificationIntents.data(AgentAskIntents.CHOICE, ask.chatId, qid, i.toString())
            val pending = PendingIntent.getBroadcast(context, data.hashCode(), Intent(context, AgentAskReceiver::class.java).setData(data), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            actions += NotificationCompat.Action.Builder(0, option.title.take(LABEL_CHARS), pending).setAuthenticationRequired(unlock).build()
        }
        if (replies.reply != null) {
            val data = NotificationIntents.data(AgentAskIntents.REPLY, ask.chatId, qid)
            actions += reply(Intent(context, AgentAskReceiver::class.java).setData(data), data.hashCode(), unlock)
        }
        return actions
    }

    /**
     * Reply on [chatId]'s finished message, or null where it isn't offered: it needs the phone unlocked as an agent's
     * answers do, so not below Android 12 nor with Lock Locus on, and never for a locked chat. It can be sent once
     * (FLAG_ONE_SHOT, which holds after Locus was closed too), and a newer notice of the chat replaces it.
     */
    fun finishedReply(chatId: String, lock: AskLock): NotificationCompat.Action? {
        if (lock.locked(chatId) || !AskButton.CHAT_REPLY.offered(lock.privacy, Build.VERSION.SDK_INT)) return null
        val data = FinishedReplyIntents.data(chatId)
        val intent = Intent(context, FinishedReplyReceiver::class.java).setData(data.toUri())
        return reply(intent, data.hashCode(), AskButton.CHAT_REPLY.unlock(lock.privacy), PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_CANCEL_CURRENT)
    }

    /** Opens Locus on [chatId]'s chat; one request code per chat, so each notification keeps its own chat. */
    fun open(chatId: String?, kind: String = "open"): PendingIntent? = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
        // Without a chat every notification opens the same thing, so they share request code 0 and one intent.
        if (chatId != null) OpenChatLink.attach(context, NotificationIntents.forActivity(it, kind, chatId), chatId) else OpenChatLink.markHome(it)
        PendingIntent.getActivity(context, chatId?.let { id -> (id + if (kind == "open") "" else "#$kind").hashCode() } ?: 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** Deny then Allow, each built by [build] (null: not offered); Allow only where Android can ask for the unlock, and not with Lock Locus on. */
    private fun allowDeny(lock: AppLockSettings, allow: Boolean, build: (approve: Boolean, label: String) -> NotificationCompat.Action?): List<NotificationCompat.Action> =
        listOf(false to context.getString(R.string.data_notif_action_deny), true to context.getString(R.string.data_notif_action_allow))
            .filter { (approve, _) -> (allow || !approve) && AskButton.approval(approve).offered(lock, Build.VERSION.SDK_INT) }
            .mapNotNull { (approve, label) -> build(approve, label) }

    /**
     * Reply with typed text. Mutable so the system can add the text; the intent is explicit (our own receiver) and
     * names what it answers only in its data, which a sender can't replace without FILL_IN_DATA (#371).
     */
    private fun reply(intent: Intent, requestCode: Int, unlock: Boolean, flags: Int = PendingIntent.FLAG_UPDATE_CURRENT): NotificationCompat.Action {
        val input = RemoteInput.Builder(AgentService.KEY_REPLY).setLabel(context.getString(R.string.data_notif_reply_hint)).build()
        val pending = PendingIntent.getBroadcast(context, requestCode, intent, PendingIntent.FLAG_MUTABLE or flags)
        return NotificationCompat.Action.Builder(0, context.getString(R.string.data_notif_action_reply), pending)
            .addRemoteInput(input)
            .setAllowGeneratedReplies(false)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .setAuthenticationRequired(unlock)
            .build()
    }

    private companion object {
        /** An action's label is cut to this length. */
        const val LABEL_CHARS = 40
    }
}
