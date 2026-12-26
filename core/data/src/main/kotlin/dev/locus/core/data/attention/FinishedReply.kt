package dev.locus.core.data.attention

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import dagger.hilt.android.AndroidEntryPoint
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.agent.AgentService
import dev.locus.core.data.agent.NotificationIntents
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.model.ImportedChats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Reply on a finished message ([FinishedNotices]). As for a question's Reply (#371), only the intent's data names the
 * chat: whoever sends the PendingIntent can't replace that, and only the typed text is read from what's delivered.
 */
internal object FinishedReplyIntents {
    const val REPLY = "finished-reply"

    fun data(chatId: String): String = NotificationIntents.uri(REPLY, chatId)

    /** The chat and the text, or null for any other data and for a reply without words. */
    fun reply(data: String?, text: String?): Pair<String, String>? {
        val chatId = NotificationIntents.parts(data, REPLY)?.singleOrNull()?.takeIf { it.isNotEmpty() }
        val words = text?.trim()?.takeIf { it.isNotEmpty() }
        return if (chatId == null || words == null) null else chatId to words
    }
}

/** Sends a reply to the chat its notification was about, as the chat's own box would, whether or not the chat is open. */
class ChatReplies @Inject constructor(
    private val runner: AgentRunner,
    private val agents: ExternalAgents,
    private val conversations: ConversationRepository,
) {
    /** False when the chat is gone or takes no messages; nothing was sent then. */
    suspend fun send(chatId: String, text: String): Boolean {
        val chat = conversations.get(chatId)
        return when {
            chat == null || ImportedChats.isImported(chatId) -> false
            chat.external -> agents.reply(chatId, text)
            else -> {
                runner.send(chatId, text)
                true
            }
        }
    }
}

/**
 * Whether [button]'s answer may act, decided as [gateNotificationAnswer] does but for work that goes on after the
 * decision: a phone that reads locked is checked again for a moment. [read] gives the state each time.
 */
internal suspend fun answerAllowed(button: AskButton, chatId: String, read: () -> UnlockState): Boolean {
    repeat(NotificationAnswerGate.RECHECKS) {
        val decision = NotificationAnswerGate.decide(button, read(), chatId)
        if (decision != NotificationAnswerGate.Decision.WAIT_FOR_DEVICE) return decision == NotificationAnswerGate.Decision.ACT
        delay(NotificationAnswerGate.RECHECK_MS)
    }
    return NotificationAnswerGate.allows(button, read(), chatId)
}

/**
 * Carries out Reply: [send]s [text] to [chatId] when [allowed], and says how it went. A send that throws counts as not
 * sent: the user is told rather than left with a spinner.
 */
internal suspend fun replyFromNotification(
    chatId: String,
    text: String,
    allowed: suspend () -> Boolean,
    send: suspend (String, String) -> Boolean,
    done: (sent: Boolean) -> Unit,
) {
    val sent = try {
        allowed() && send(chatId, text)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
    done(sent)
}

/** Reply typed (or spoken, on a watch or glasses) into a finished notification (docs/design/needs-you.md, "Finished"). */
@AndroidEntryPoint
class FinishedReplyReceiver : BroadcastReceiver() {
    @Inject lateinit var replies: ChatReplies

    @Inject lateinit var appLock: AppLock

    @Inject @ApplicationScope
    lateinit var scope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent) {
        val typed = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(AgentService.KEY_REPLY)?.toString()
        val (chatId, text) = FinishedReplyIntents.reply(intent.dataString, typed) ?: return
        val app = context.applicationContext
        // Held until the message is on its way: Locus may have been started just for this broadcast.
        val pending = goAsync()
        scope.launch {
            try {
                replyFromNotification(
                    chatId, text,
                    allowed = {
                        // A process started for this reply reads the lock's settings first; until then every chat counts as locked.
                        withTimeoutOrNull(LOCK_READ_MS) { appLock.status.first { it != null } }
                        answerAllowed(AskButton.CHAT_REPLY, chatId) { UnlockState.read(app, appLock) }
                    },
                    send = replies::send,
                    done = { sent ->
                        val lock = AskLock.of(appLock.status.value?.settings)
                        if (sent) FinishedNotices.replied(app, chatId, text, lock) else FinishedNotices.notSent(app, chatId, lock)
                    },
                )
            } finally {
                pending?.finish()
            }
        }
    }

    private companion object {
        /** Well within the 10 seconds a receiver gets. */
        const val LOCK_READ_MS = 4_000L
    }
}
