package dev.locus.core.data.acp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// An agent chat's sign-in and session end beside [ExternalAgentSession]: the sign-in check before session/new
// (with the agent's own `auth/status`, protocol/v1/authentication) and session/close when the chat is left.

/** The agent's word that its sign-in changed (protocol/v1/authentication, "Status updates"). */
internal const val AUTH_STATUS_UPDATE = "auth/status_update"

/**
 * How long `auth/status` may take before session/new goes on without it: the spec asks agents to answer quickly, and
 * claude-agent-acp bounds its own probe at 5 s (then answers "unknown").
 */
internal val AUTH_STATUS_TIMEOUT = 6.seconds

/** How long session/close may take when the chat is left: then the program is stopped anyway. */
internal val CLOSE_TIMEOUT = 3.seconds

/**
 * Why the agent needs a sign-in before session/new, or null to go on. On the phone, Locus's own check ([fileCheck]) first:
 * it only asks whether the sign-in file is there, in milliseconds, where the agent's `auth/status` may first run the vendor's
 * CLI (claude-agent-acp's probe takes up to 5 s). The agent's answer ([agentSays]), where it advertises auth.status,
 * decides when that check can't tell, and over SSH, where Locus has no check. Its failure or `unknown` goes on.
 */
internal suspend fun signInFirst(
    where: ExternalWhere,
    info: AcpAgentInfo?,
    fileCheck: suspend () -> Boolean?,
    agentSays: suspend () -> AcpAuthStatus,
): ExternalPhase.SignIn.Why? {
    val found = if (where is ExternalWhere.Phone) fileCheck() else null
    val said = if (found == null && info?.authStatus == true) {
        runCatching { agentSays() }.onFailure { if (it is CancellationException) throw it }.getOrNull()?.state
    } else {
        null
    }
    return when {
        found == false -> ExternalPhase.SignIn.Why.NO_CREDENTIAL
        said == AcpAuthStatus.State.UNAUTHENTICATED -> ExternalPhase.SignIn.Why.AGENT_SAID
        else -> null
    }
}

/** The sign-in phase for [info]'s methods: the agent's own, and on the phone the command to run in Locus's terminal. */
internal fun ExternalAgentSpec.signInPhase(where: ExternalWhere, info: AcpAgentInfo?, why: ExternalPhase.SignIn.Why, stderr: String = ""): ExternalPhase.SignIn {
    val methods = info?.authMethods.orEmpty()
    val terminal = if (where is ExternalWhere.Phone) {
        methods.firstOrNull { it.terminal }?.let { m -> (listOf(command) + m.args.map(::shellWord)).joinToString(" ") } ?: signIn
    } else {
        null
    }
    return ExternalPhase.SignIn(methods.filter { !it.terminal || where is ExternalWhere.Phone }, terminal, why, stderr)
}

private fun shellWord(s: String) = "'" + s.replace("'", "'\\''") + "'"

/** session/close for a chat being left: a refusal, an error or no answer within [timeout] changes nothing. */
internal suspend fun AcpClient.closeQuietly(sessionId: String, timeout: Duration) {
    withContext(NonCancellable) { runCatching { closeSession(sessionId, timeout) } }
}
