package dev.locus.core.data.acp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// An agent chat's sign-in and its sessions' ends beside [ExternalAgentSession]: the sign-in check before session/new
// (with the agent's own `auth/status`, protocol/v1/authentication), session/close when the chat is left and session/delete.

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
 * [optional]: the agent needs no sign-in, so nothing stops it here.
 */
internal suspend fun signInFirst(
    where: ExternalWhere,
    info: AcpAgentInfo?,
    fileCheck: suspend () -> Boolean?,
    optional: Boolean = false,
    agentSays: suspend () -> AcpAuthStatus,
): ExternalPhase.SignIn.Why? {
    // An agent that works without a sign-in ([ExternalAgentSpec.signInOptional]): not being signed in is normal, so neither
    // answer would stop it, and neither is asked.
    if (optional) return null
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

/**
 * The chat after `auth/status_update` said [status]: a sign-out while it's open and idle (a token expired, a sign-out in
 * another terminal) shows the sign-in now rather than at the next message. Only from an agent that advertises auth.status;
 * during a turn the turn's own error says so. Not for an agent that needs no sign-in ([ExternalAgentSpec.signInOptional]). Applied in one step, so updates apply in the order they came.
 */
internal fun ExternalChatState.signedOut(status: AcpAuthStatus, spec: ExternalAgentSpec, where: ExternalWhere): ExternalChatState {
    val out = status.state == AcpAuthStatus.State.UNAUTHENTICATED && agent?.authStatus == true && phase == ExternalPhase.Ready &&
        !spec.signInOptional
    return if (out) copy(phase = spec.signInPhase(where, agent, ExternalPhase.SignIn.Why.AGENT_SAID)) else this
}

/** session/close for a chat being left, where [info] offers it: a refusal, an error or no answer within [timeout] changes nothing. */
internal suspend fun AcpClient.closeQuietly(info: AcpAgentInfo?, sessionId: String?, timeout: Duration) {
    if (info?.closeSession != true || sessionId == null) return
    withContext(NonCancellable) { runCatching { closeSession(sessionId, timeout) } }
}

/** session/delete for [sessionId] where [info] offers it; an agent that doesn't gets "method not found" without being asked. */
internal suspend fun AcpClient.deleteIfOffered(info: AcpAgentInfo?, sessionId: String, timeout: Duration) {
    if (info?.deleteSession != true) throw AcpException(AcpException.METHOD_NOT_FOUND, "Method not found: session/delete")
    deleteSession(sessionId, timeout)
}

/**
 * Whether [e] from the agent means "sign in": ACP's auth_required code, and either the agent's words say so
 * ([AcpException.mentionsSignIn]) or Locus's check ([signedIn]) finds no sign-in. A -32000 about something else from an
 * agent that is signed in (Kiro's "temporarily suspended") is the agent's error, not a sign-in.
 */
internal suspend fun ExternalAgentSpec.wantsSignIn(e: AcpException, signedIn: suspend () -> Boolean?): Boolean =
    e.code == AcpException.AUTH_REQUIRED && (e.mentionsSignIn || (!signInOptional && signedIn() == false))

/**
 * Whether an agent that needs no sign-in ([ExternalAgentSpec.signInOptional]) failed session/new for want of a model it
 * can use without one: OpenCode's "No models are available" (-32603, anomalyco/opencode v2.5.1
 * packages/cli/src/acp/catalog.ts) when its free models are gone or turned off, and it isn't signed in.
 */
internal suspend fun ExternalAgentSpec.noFreeModels(e: AcpException, signedIn: suspend () -> Boolean?): Boolean =
    signInOptional && (e.message.orEmpty() + " " + e.data?.toString().orEmpty()).contains(NO_MODELS, ignoreCase = true) && signedIn() == false

/** OpenCode's session/new error when it has no model to use ([noFreeModels]). */
private const val NO_MODELS = "No models are available"
