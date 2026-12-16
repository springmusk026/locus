package dev.locus.core.data.acp

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicLong

/**
 * A question an agent asks in its chat (`elicitation/create`): a form to fill in, or a link to open. [opened]: a link
 * the user agreed to open; the card stays, saying to finish in the browser, until the agent says it's done
 * (`elicitation/complete`) or the user closes it.
 */
data class ExternalQuestion(val id: Long, val request: AcpElicitation, val opened: Boolean = false) {
    /** Still waiting for the user to answer (an opened link no longer is). */
    val waiting: Boolean get() = !opened
}

/**
 * The questions waiting in one agent chat, each until the user answers it ([answer]), the agent withdraws it
 * (`$/cancel_request` cancels [ask]), or the turn ends ([cancelAll], answered "cancel" as permissions are). Every
 * change goes to [onChange] with the list as it stands, for the chat's state.
 */
internal class ExternalQuestionDesk(private val onChange: (List<ExternalQuestion>) -> Unit) {
    private val ids = AtomicLong(0)
    private val waiting = LinkedHashMap<Long, CompletableDeferred<AcpElicitAnswer>>()
    private val shown = LinkedHashMap<Long, ExternalQuestion>()

    /** Shows [request] and waits for the user; an accepted link stays shown as opened. */
    suspend fun ask(request: AcpElicitation): AcpElicitAnswer {
        val id = ids.incrementAndGet()
        val deferred = CompletableDeferred<AcpElicitAnswer>()
        synchronized(this) {
            waiting[id] = deferred
            shown[id] = ExternalQuestion(id, request)
        }
        publish()
        var answer: AcpElicitAnswer? = null
        try {
            return deferred.await().also { answer = it }
        } finally {
            synchronized(this) {
                waiting.remove(id)
                val q = shown[id]
                // A link the user agreed to open stays until the agent says it's done; everything else goes.
                if (q != null && q.request.mode == AcpElicitation.Mode.URL && answer is AcpElicitAnswer.Accept) shown[id] = q.copy(opened = true) else shown.remove(id)
            }
            publish()
        }
    }

    /** The user's [answer] to question [id]; false when it no longer waits (answered elsewhere, withdrawn, the turn ended). */
    fun answer(id: Long, answer: AcpElicitAnswer): Boolean {
        val deferred = synchronized(this) { waiting.remove(id) } ?: return false
        return deferred.complete(answer)
    }

    /** Closes an opened link's card (the user is done, or the agent said so with [complete]). */
    fun dismiss(id: Long) {
        val removed = synchronized(this) { shown[id]?.takeIf { it.opened }?.let { shown.remove(id) } }
        if (removed != null) publish()
    }

    /** `elicitation/complete` for [elicitationId]: its opened link's card goes. Unknown or finished ids are ignored. */
    fun complete(elicitationId: String) {
        val id = synchronized(this) { shown.values.firstOrNull { it.request.elicitationId == elicitationId }?.id } ?: return
        val pending = synchronized(this) { waiting.remove(id) }
        // Completed before the user answered: nothing is left to ask.
        if (pending != null) pending.complete(AcpElicitAnswer.Cancel) else dismiss(id)
    }

    /** Every waiting question answered "cancel" and every card closed: Stop, or the agent's connection ended. */
    fun cancelAll() {
        val pending = synchronized(this) {
            shown.clear()
            waiting.values.toList().also { waiting.clear() }
        }
        publish()
        pending.forEach { it.complete(AcpElicitAnswer.Cancel) }
    }

    private fun publish() = onChange(synchronized(this) { shown.values.toList() })
}
