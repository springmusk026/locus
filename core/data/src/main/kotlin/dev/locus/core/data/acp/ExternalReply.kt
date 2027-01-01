package dev.locus.core.data.acp

import dev.locus.core.data.agent.ExternalRuns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch

/** Nothing runs, starts, asks or waits to go; a message waiting for a sign-in doesn't count: it goes after the sign-in. */
internal val ExternalChatState.idle: Boolean
    get() = !working && !connecting && permissions.isEmpty() && questions.none { it.waiting } && (queued == null || phase is ExternalPhase.SignIn)

/** Whether a turn goes no further until the user answers ([waits]). */
internal enum class Waits {
    /** Nothing is asked, or something else of the turn runs. */
    NO,

    /** It asks, and a step it announced may run: some agents say so only with the step's first progress. */
    MAYBE,
    YES,
}

/**
 * Whether the turn waits for the user: the agent asks, Auto isn't checking anything, and no other step of it runs. What is
 * asked without naming a step (a question, or Locus's own about a file) may come from any unfinished one.
 */
internal val ExternalChatState.waits: Waits
    get() {
        val asked = questions.filter { it.waiting }
        if (checking > 0 || (permissions.isEmpty() && asked.isEmpty())) return Waits.NO
        val unnamed = asked.count { it.request.toolCallId == null } + permissions.count { it.fromLocus }
        val others = unfinished - permissions.map { it.call.id }.toSet() - asked.mapNotNull { it.request.toolCallId }.toSet()
        return when {
            others.values.count { it == AcpToolStatus.IN_PROGRESS } > unnamed -> Waits.NO
            others.size > unnamed -> Waits.MAYBE
            else -> Waits.YES
        }
    }

/** The steps that haven't ended, by id. */
private val ExternalChatState.unfinished: Map<String, AcpToolStatus>
    get() = transcript.items.mapNotNull { (it as? ExternalItem.Tool)?.call }
        .filter { it.status == AcpToolStatus.PENDING || it.status == AcpToolStatus.IN_PROGRESS }
        .associate { it.id to it.status }

/** How long a step that was only announced counts as running while the turn asks: one that runs says so well before. */
internal const val ANNOUNCED_MS = 10 * 60 * 1000L

/**
 * Whether the turn only waits for the user. One that may ([Waits.MAYBE]) does once nothing about its steps and requests has
 * changed for [ANNOUNCED_MS].
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<ExternalChatState>.onlyWaits(): Flow<Boolean> =
    map { s -> Triple(s.waits, s.unfinished, s.permissions.map { it.id }) }.distinctUntilChanged().transformLatest { (waits) ->
        emit(waits == Waits.YES)
        if (waits == Waits.MAYBE) {
            delay(ANNOUNCED_MS)
            emit(true)
        }
    }.distinctUntilChanged()

/** The open chats whose turn [onlyWaits], so that it doesn't keep the phone awake (docs/design/stay-awake.md). */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<Map<String, ExternalAgentSession>>.waitingForUser(): Flow<Set<String>> = flatMapLatest { open ->
    val each = open.map { (id, session) -> session.state.onlyWaits().map { only -> id.takeIf { only } } }
    if (each.isEmpty()) flowOf(emptySet()) else combine(each) { it.filterNotNull().toSet() }
}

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
