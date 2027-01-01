package dev.locus.core.data.agent

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update

/**
 * That the screen-off time ran out, what the user was told about it, and what they said (docs/design/stay-awake.md): one
 * notification for each reason, not one per run, and a chat that closed the notice doesn't get that reason back. Both hold
 * until the day really has time again ([offerAgain]). Kept in memory, so after a restart it may be said once more.
 */
class WakeNotices internal constructor() {
    /** Why what runs now gets no more time with the screen off; null while it does, or nothing runs. [AgentService] says so. */
    internal val stop = MutableStateFlow<WakeStop?>(null)

    /** Chats whose user closed the notice, with the reason it gave. Not in [RunState], which each run starts afresh. */
    private val _closed = MutableStateFlow(emptySet<Pair<String, WakeStop>>())
    internal val closed: StateFlow<Set<Pair<String, WakeStop>>> = _closed.asStateFlow()

    /** What a notification has said. */
    private val told = mutableSetOf<WakeStop>()

    /** What the notification up now says. */
    private var posted: WakeStop? = null

    /** What was taken down while still up (the run waited or ended, or there was another reason), not closed by the user. */
    private val withdrawn = mutableSetOf<WakeStop>()

    private val _keepGoing = MutableStateFlow(false)

    /** "Keep going": what runs now may pass the day's usual limit, until all of it is done ([endKeepGoing]). */
    internal val keepGoing: StateFlow<Boolean> = _keepGoing.asStateFlow()

    /**
     * [stop] as chat [chatId] shows it while it is among the [working] ones, for a coding agent's chat; Locus's own have it in
     * [RunState.noticeNote].
     */
    fun shownIn(chatId: String, working: Flow<Set<String>>): Flow<WakeStop?> =
        combine(stop, closed, working) { why, closed, chats -> why?.takeIf { chatId in chats && chatId to it !in closed } }.distinctUntilChanged()

    fun keepGoing() {
        _keepGoing.value = true
    }

    /** Nothing runs any more: the next run starts under the usual limit. What the user was asked before may be asked again. */
    internal fun endKeepGoing() {
        if (_keepGoing.compareAndSet(expect = true, update = false)) forgetTold(WakeStop.entries)
    }

    /**
     * Whether a notification should say [why] now: true the first time; false to put it back without a sound, when it was
     * taken down before the user did anything about it; null when they know already.
     */
    @Synchronized
    internal fun tell(why: WakeStop): Boolean? {
        val alert = when {
            _closed.value.any { it.second == why } -> null
            told.add(why) -> true
            why in withdrawn -> false
            else -> null
        }
        if (alert != null) {
            posted = why
            withdrawn -= why
        }
        return alert
    }

    @Synchronized
    internal fun withdrawn() {
        posted?.let { withdrawn += it }
    }

    internal fun isClosed(chatId: String, why: WakeStop): Boolean = chatId to why in _closed.value

    fun close(chatId: String, why: WakeStop) = _closed.update { it + (chatId to why) }

    /** [chatId] is deleted. */
    internal fun forget(chatId: String) = _closed.update { all -> all.filterTo(mutableSetOf()) { it.first != chatId } }

    /** The day has time again: of its [usual] limit, or only of the longer one, whose end is then news again. */
    internal fun offerAgain(usual: Boolean) {
        val reasons = if (usual) WakeStop.entries else listOf(WakeStop.LONG_LIMIT)
        _closed.update { all -> all.filterTo(mutableSetOf()) { it.second !in reasons } }
        forgetTold(reasons)
    }

    @Synchronized
    private fun forgetTold(reasons: List<WakeStop>) {
        told.removeAll(reasons.toSet())
        withdrawn.removeAll(reasons.toSet())
    }
}
