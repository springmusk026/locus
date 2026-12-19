package dev.locus.core.data.attention

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import dagger.hilt.android.AndroidEntryPoint
import dev.locus.core.data.acp.AcpElicitAnswer
import dev.locus.core.data.acp.AcpOptionKind
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.data.agent.AgentService
import dev.locus.core.data.agent.NotificationIntents
import dev.locus.core.data.lock.AppLock
import javax.inject.Inject

/**
 * What a button on a coding agent's notification answers. As for Locus's own questions (#371), only the intent's
 * data names the chat, the request and the choice: a sender can't replace it, and from the delivered intent only the
 * Reply's typed text is read.
 */
internal object AgentAskIntents {
    const val PERMISSION = "agent-permission"
    const val CHOICE = "agent-choice"
    const val REPLY = "agent-reply"

    sealed interface Answer {
        val chatId: String
        val id: Long

        /** The key of the item it answers, to take its notification down. */
        val key: String

        data class Permission(override val chatId: String, override val id: Long, val optionId: String) : Answer {
            override val key: String get() = "$chatId:permission:$id"
        }

        data class Choice(override val chatId: String, override val id: Long, val index: Int) : Answer {
            override val key: String get() = "$chatId:elicitation:$id"
        }

        data class Reply(override val chatId: String, override val id: Long, val text: String) : Answer {
            override val key: String get() = "$chatId:elicitation:$id"
        }
    }

    /** [data] is the delivered intent's data string; [reply] the RemoteInput text, if any. Null for anything else. */
    fun answer(data: String?, reply: String?): Answer? =
        permission(NotificationIntents.parts(data, PERMISSION)) ?: choice(NotificationIntents.parts(data, CHOICE))
            ?: reply(NotificationIntents.parts(data, REPLY), reply)

    /** chatId, request id, option id. */
    private fun permission(p: List<String>?): Answer? =
        p?.takeIf { it.size == PERMISSION_PARTS && it[0].isNotEmpty() && it[2].isNotEmpty() }
            ?.let { parts -> parts[1].toLongOrNull()?.let { Answer.Permission(parts[0], it, parts[2]) } }

    /** chatId, request id, button index. */
    private fun choice(p: List<String>?): Answer? = p?.takeIf { it.size == CHOICE_PARTS && it[0].isNotEmpty() }?.let { parts ->
        val id = parts[1].toLongOrNull()
        val index = parts[2].toIntOrNull()?.takeIf { it >= 0 }
        if (id == null || index == null) null else Answer.Choice(parts[0], id, index)
    }

    /** chatId, request id; the text comes from RemoteInput. */
    private fun reply(p: List<String>?, text: String?): Answer? = p?.takeIf { it.size == 2 && it[0].isNotEmpty() }?.let { parts ->
        val id = parts[1].toLongOrNull()
        if (id == null || text == null) null else Answer.Reply(parts[0], id, text)
    }

    private const val PERMISSION_PARTS = 3
    private const val CHOICE_PARTS = 3
}

/** Where a notification's answer goes: the agent chats' sessions ([ExternalAgents]), or a fake in tests. */
interface AgentAskTarget {
    /** False when the chat's session is gone or the request no longer waits. */
    fun answerPermission(chatId: String, id: Long, optionId: String): Boolean

    /** The question [id] waiting in chat [chatId], or null. */
    fun question(chatId: String, id: Long): ExternalQuestion?

    fun answerQuestion(chatId: String, id: Long, answer: AcpElicitAnswer): Boolean
}

/**
 * Answers a coding agent's request from its notification. Returns false when nothing was answered: the session is
 * gone (Locus was closed meanwhile), the request was answered or withdrawn already, or the reply doesn't fit the
 * question's form. The notification is then taken down either way; a question that still waits shows again from the
 * list, and its tap opens the chat.
 */
internal fun answerAgentAsk(answer: AgentAskIntents.Answer, target: AgentAskTarget): Boolean = when (answer) {
    is AgentAskIntents.Answer.Permission -> target.answerPermission(answer.chatId, answer.id, answer.optionId)
    is AgentAskIntents.Answer.Choice -> target.question(answer.chatId, answer.id)?.request
        ?.let { request -> QuestionReplies.of(request).choose(request, answer.index) }
        ?.let { target.answerQuestion(answer.chatId, answer.id, it) } == true
    is AgentAskIntents.Answer.Reply -> target.question(answer.chatId, answer.id)?.request
        ?.let { request -> QuestionReplies.of(request).reply(request, answer.text) }
        ?.let { target.answerQuestion(answer.chatId, answer.id, it) } == true
}

/**
 * Which button [this] answer is: a permission answer is Deny only when its option ([optionKind], from the waiting
 * request) rejects once; any other option, or one no longer found, counts as Allow. A choice or Reply is
 * [AskButton.AGENT_ANSWER].
 */
internal fun AgentAskIntents.Answer.button(optionKind: AcpOptionKind?): AskButton = when (this) {
    is AgentAskIntents.Answer.Permission -> AskButton.approval(optionKind != AcpOptionKind.REJECT_ONCE)
    is AgentAskIntents.Answer.Choice, is AgentAskIntents.Answer.Reply -> AskButton.AGENT_ANSWER
}

/**
 * The receiver's decision ([gateNotificationAnswer]): refused until the unlock, nothing is answered and the request
 * waits, and [openLocus] gets its key (its notification is posted again, and its tap opens the chat). Otherwise it's
 * answered, and when that answered nothing [dismiss] gets the key.
 */
internal fun agentAskFromNotification(
    answer: AgentAskIntents.Answer,
    optionKind: AcpOptionKind?,
    check: AnswerCheck,
    target: AgentAskTarget,
    openLocus: (String) -> Unit,
    dismiss: (String) -> Unit,
) = gateNotificationAnswer(
    answer.button(optionKind),
    answer.chatId,
    check,
    act = { if (!answerAgentAsk(answer, target)) dismiss(answer.key) },
    refuse = { openLocus(answer.key) },
)

/** A button or Reply on a coding agent's notification (docs/design/needs-you.md). */
@AndroidEntryPoint
class AgentAskReceiver : BroadcastReceiver() {
    @Inject lateinit var agents: ExternalAgents

    @Inject lateinit var notifier: AttentionNotifier

    @Inject lateinit var appLock: AppLock

    override fun onReceive(context: Context, intent: Intent) {
        val reply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(AgentService.KEY_REPLY)?.toString()
        val answer = AgentAskIntents.answer(intent.dataString, reply) ?: return
        val target = object : AgentAskTarget {
            override fun answerPermission(chatId: String, id: Long, optionId: String) = agents.answerPermission(chatId, id, optionId)
            override fun question(chatId: String, id: Long) = agents.question(chatId, id)
            override fun answerQuestion(chatId: String, id: Long, answer: AcpElicitAnswer) = agents.answerQuestion(chatId, id, answer)
        }
        val kind = (answer as? AgentAskIntents.Answer.Permission)?.let { p -> agents.permission(p.chatId, p.id)?.options?.firstOrNull { it.id == p.optionId }?.kind }
        // Answered: the item leaves the list and its notification goes. Nothing answered: the notification goes and a
        // request still waiting is posted again from the list. Refused until the unlock: it's posted again to open Locus.
        agentAskFromNotification(answer, kind, ReceiverAnswerCheck(this, context, appLock), target, openLocus = notifier::remind, dismiss = notifier::dismiss)
    }
}
