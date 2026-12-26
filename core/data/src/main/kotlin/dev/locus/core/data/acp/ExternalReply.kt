package dev.locus.core.data.acp

import dev.locus.core.data.agent.ExternalRuns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Nothing runs, starts, asks or waits to go; a message waiting for a sign-in doesn't count: it goes after the sign-in. */
internal val ExternalChatState.idle: Boolean
    get() = !working && !connecting && permissions.isEmpty() && questions.none { it.waiting } && (queued == null || phase is ExternalPhase.SignIn)

/**
 * Opens [chatId]'s session and sends to it with [start], holding the foreground service from before the agent starts
 * until it's idle: Android lets the service start only right after the user's tap on a notification, and starting an
 * agent can outlast that. Null, with nothing held, when [start] finds no chat.
 */
internal suspend fun ExternalRuns.holding(chatId: String, scope: CoroutineScope, start: suspend () -> ExternalAgentSession?): ExternalAgentSession? {
    busy(chatId, true)
    var session: ExternalAgentSession? = null
    try {
        session = start()
    } finally {
        if (session == null) busy(chatId, false)
    }
    val opened = session ?: return null
    // ATOMIC: a scope that ends now still gives back what's held.
    scope.launch(start = CoroutineStart.ATOMIC) {
        try {
            opened.state.first { it.idle }
        } finally {
            busy(chatId, false)
        }
    }
    return opened
}
