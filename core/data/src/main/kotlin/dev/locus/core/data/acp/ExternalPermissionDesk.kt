package dev.locus.core.data.acp

import dev.locus.core.model.ReviewAudit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.selects.select

/**
 * The permission requests waiting for the user in one chat ([ExternalChatState.permissions]): the agent's
 * session/request_permission and Locus's own question before a write to the agent's settings. Each waits until the
 * user answers it ([answer]) or the turn ends ([cancelAll], answered "cancelled" as the spec requires).
 * With [auto], the agent's own are checked first and may never reach the user; Locus's own always do.
 */
internal class ExternalPermissionDesk(
    private val state: MutableStateFlow<ExternalChatState>,
    private val auto: ExternalAuto? = null,
    /** Saves the chat, whose transcript says what Auto decided. */
    private val changed: () -> Unit = {},
) {
    private val waiting = LinkedHashMap<Long, CompletableDeferred<String?>>()

    /** [asks] answered by [ruled] or by the user; the chosen option id, or null when cancelled. */
    private suspend fun answered(asks: ExternalPermission, ruled: suspend () -> ExternalAuto.Ruling? = { null }): String? {
        val answer = CompletableDeferred<String?>()
        synchronized(waiting) { waiting[asks.id] = answer }
        return try {
            val ruling = answer.unlessAnswered(ruled)
            if (ruling?.option != null && take(asks.id) != null) {
                ruling.audit?.let { audit -> state.update { it.copy(transcript = it.transcript.reviewed(asks.call.id, audit)) } }
                changed()
                ruling.option
            } else {
                // One stopped while it was checked is answered already: no card shows.
                if (!answer.isCompleted) state.update { it.copy(permissions = it.permissions + asks.with(ruling)) }
                answer.await()
            }
        } finally {
            take(asks.id)
            state.update { s -> s.copy(permissions = s.permissions.filter { it.id != asks.id }) }
        }
    }

    /** [work], or null as soon as this is answered (Stop). */
    private suspend fun <T> CompletableDeferred<*>.unlessAnswered(work: suspend () -> T?): T? = coroutineScope {
        val working = async { work() }
        select { working.onAwait { it }; onAwait { working.cancel(); null } }
    }

    private fun take(id: Long) = synchronized(waiting) { waiting.remove(id) }

    /** The agent's own [request]. The card shows the call as it stands: what the agent already said about it, with this request's details. */
    suspend fun ask(request: AcpPermissionRequest): String? {
        var shown: AcpToolCall? = null
        state.update { s ->
            val t = s.transcript.upsertTool(request.toolCall.id) { old -> (old?.apply(request.toolCall) ?: request.toolCall.toCall()).also { shown = it } }
            s.copy(transcript = t)
        }
        val asks = ExternalPermission(ExternalRequestIds.shared.next(), shown ?: request.toolCall.toCall(), request.options)
        return answered(asks) { auto?.let { checking { it.check(asks.call, asks.options, state.value.transcript) } } }
    }

    /** Runs [check] with the chat saying that a request is being checked. */
    private suspend fun <T> checking(check: suspend () -> T): T {
        state.update { it.copy(checking = it.checking + 1) }
        return try {
            check()
        } finally {
            state.update { it.copy(checking = it.checking - 1) }
        }
    }

    /** Locus's own question before the agent writes [content] to [path], a file that steers it or the project's tools ([id]: the card's call). */
    suspend fun allowsWrite(id: String, path: String, content: String): Boolean {
        val call = AcpToolCall(id, path, AcpToolKind.EDIT, AcpToolStatus.PENDING, listOf(AcpToolContent.Diff(path, null, content)), listOf(AcpLocation(path)))
        val allow = ExternalAgentSession.ALLOW
        val reject = ExternalAgentSession.REJECT
        val options = listOf(AcpPermissionOption(allow, allow, AcpOptionKind.ALLOW_ONCE), AcpPermissionOption(reject, reject, AcpOptionKind.REJECT_ONCE))
        return answered(ExternalPermission(ExternalRequestIds.shared.next(), call, options, fromLocus = true)) == allow
    }

    /** The user's answer to request [id]; false when it no longer waits. */
    fun answer(id: Long, optionId: String?): Boolean {
        val deferred = take(id) ?: return false
        state.update { s -> s.copy(permissions = s.permissions.filter { it.id != id }) }
        return deferred.complete(optionId)
    }

    /** Every waiting request answered "cancelled", one that's being checked too. */
    fun cancelAll() {
        val pending = synchronized(waiting) { waiting.values.toList().also { waiting.clear() } }
        state.update { it.copy(permissions = emptyList()) }
        pending.forEach { it.complete(null) }
    }
}

private fun ExternalPermission.with(ruling: ExternalAuto.Ruling?) = copy(note = ruling?.note, fix = ruling?.fix, flagged = ruling?.flagged == true)

/** What the reviewer said of the agent's question about tool call [id] ([ExternalItem.Tool.review]). */
private fun ExternalTranscript.reviewed(id: String, audit: ReviewAudit): ExternalTranscript =
    copy(items = items.map { if (it is ExternalItem.Tool && it.call.id == id) it.copy(review = audit) else it })
