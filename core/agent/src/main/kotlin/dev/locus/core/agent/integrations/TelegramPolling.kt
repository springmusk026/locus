package dev.locus.core.agent.integrations

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The remote channel's getUpdates loop (docs/design/telegram-remote.md, "Android: when to poll"): it
 * polls while [run]'s `needed` says so (an approval with buttons waits, or remote mode is on), and looks
 * again whenever `changes` emits (the remote settings or the offered approvals changed).
 *
 * A change never cancels a poll in progress (#563). Handling a message changes exactly what `changes` watches:
 * the first remote message makes the Telegram chat and saves its id, "/off" switches remote mode off, a press
 * answers an approval. A `collectLatest` here cancelled that handling half-way, so the first message was
 * dropped without a word. Changes are conflated instead and read once the poll in hand returns; a change
 * still ends a wait after an error at once, as the cancelling loop did.
 */
object TelegramPolling {
    const val MIN_BACKOFF_MS = 2_000L
    const val MAX_BACKOFF_MS = 120_000L

    /** Telegram's answers to a token it doesn't know or has revoked. */
    private const val UNAUTHORIZED = 401
    private const val NOT_FOUND = 404

    /**
     * Runs until cancelled. Errors back off from [MIN_BACKOFF_MS] to [MAX_BACKOFF_MS], or until the next change;
     * a refused token (401/404) stops polling until the next change.
     */
    suspend fun run(
        changes: Flow<*>,
        needed: suspend () -> Boolean,
        target: suspend () -> TelegramRemote.Target?,
        poll: suspend (TelegramRemote.Target) -> Unit,
    ) = coroutineScope {
        val changed = Channel<Unit>(Channel.CONFLATED)
        launch { changes.collect { changed.send(Unit) } }
        while (true) {
            changed.receive()
            pollWhileNeeded(changed, needed, target, poll)
        }
    }

    private suspend fun pollWhileNeeded(
        changed: Channel<Unit>,
        needed: suspend () -> Boolean,
        target: suspend () -> TelegramRemote.Target?,
        poll: suspend (TelegramRemote.Target) -> Unit,
    ) {
        var backoff = MIN_BACKOFF_MS
        while (needed()) {
            val t = target() ?: return
            val failed = try {
                poll(t)
                false
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Telegram.Failure) {
                // A refused token won't get better by asking again.
                if (e.status == UNAUTHORIZED || e.status == NOT_FOUND) return
                true
            } catch (_: Exception) {
                true
            }
            backoff = when {
                !failed -> MIN_BACKOFF_MS
                // A change (an approval offered, remote mode switched on) ends the wait and starts over.
                withTimeoutOrNull(backoff) { changed.receive() } != null -> MIN_BACKOFF_MS
                else -> (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
        }
    }
}
