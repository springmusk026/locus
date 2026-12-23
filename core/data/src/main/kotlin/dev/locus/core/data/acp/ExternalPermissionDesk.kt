package dev.locus.core.data.acp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * The permission requests waiting for the user in one chat ([ExternalChatState.permissions]): the agent's
 * session/request_permission and Locus's own question before a write to the agent's settings. Each waits until the
 * user answers it ([answer]) or the turn ends ([cancelAll], answered "cancelled" as the spec requires).
 */
internal class ExternalPermissionDesk(private val state: MutableStateFlow<ExternalChatState>) {
    private val waiting = LinkedHashMap<Long, CompletableDeferred<String?>>()

    /** Asks the user; returns the chosen option id, or null when cancelled. */
    suspend fun ask(call: AcpToolCall, options: List<AcpPermissionOption>, fromLocus: Boolean): String? {
        val id = ExternalRequestIds.shared.next()
        val deferred = CompletableDeferred<String?>()
        synchronized(waiting) { waiting[id] = deferred }
        state.update { it.copy(permissions = it.permissions + ExternalPermission(id, call, options, fromLocus)) }
        return try {
            deferred.await()
        } finally {
            synchronized(waiting) { waiting.remove(id) }
            state.update { s -> s.copy(permissions = s.permissions.filter { it.id != id }) }
        }
    }

    /** The agent's own [request]. The card shows the call as it stands: what the agent already said about it, with this request's details. */
    suspend fun ask(request: AcpPermissionRequest): String? {
        var shown: AcpToolCall? = null
        state.update { s ->
            val t = s.transcript.upsertTool(request.toolCall.id) { old -> (old?.apply(request.toolCall) ?: request.toolCall.toCall()).also { shown = it } }
            s.copy(transcript = t)
        }
        return ask(shown ?: request.toolCall.toCall(), request.options, fromLocus = false)
    }

    /** Locus's own question before the agent writes [content] to [path], a file that steers it or the project's tools ([id]: the card's call). */
    suspend fun allowsWrite(id: String, path: String, content: String): Boolean {
        val call = AcpToolCall(id, path, AcpToolKind.EDIT, AcpToolStatus.PENDING, listOf(AcpToolContent.Diff(path, null, content)), listOf(AcpLocation(path)))
        val allow = ExternalAgentSession.ALLOW
        val reject = ExternalAgentSession.REJECT
        return ask(call, listOf(AcpPermissionOption(allow, allow, AcpOptionKind.ALLOW_ONCE), AcpPermissionOption(reject, reject, AcpOptionKind.REJECT_ONCE)), fromLocus = true) == allow
    }

    /** The user's answer to request [id]; false when it no longer waits. */
    fun answer(id: Long, optionId: String?): Boolean {
        val deferred = synchronized(waiting) { waiting.remove(id) } ?: return false
        state.update { s -> s.copy(permissions = s.permissions.filter { it.id != id }) }
        return deferred.complete(optionId)
    }

    /** Every waiting request answered "cancelled". */
    fun cancelAll() {
        val pending = synchronized(waiting) { waiting.values.toList().also { waiting.clear() } }
        state.update { it.copy(permissions = emptyList()) }
        pending.forEach { it.complete(null) }
    }
}
