package dev.locus.core.ondevice.gguf

import dev.locus.core.model.DeviceState
import dev.locus.core.model.PowerPolicy
import java.util.concurrent.ConcurrentHashMap

/** The bridge's state calls, behind an interface so [GgufKvTurns] is tested on the JVM with a fake. */
internal interface LlamaState {
    /** Writes the session's KV cache and its tokens to [path]; the bytes written, 0 on failure. */
    fun save(handle: Long, path: String): Long

    /** Replaces the session's KV cache with [path]'s; false (the cache then empty) on any failure. */
    fun load(handle: Long, path: String, maxTokens: Int): Boolean
}

/**
 * [LlamaState] in llama.cpp. A library built before these calls existed has no such symbols: that, like any
 * failure, is a failed load or save, and the turn reads the transcript in full as before.
 */
internal object NativeLlamaState : LlamaState {
    override fun save(handle: Long, path: String): Long = runCatching { LlamaNative.nativeSaveState(handle, path) }.getOrDefault(0L)

    override fun load(handle: Long, path: String, maxTokens: Int): Boolean =
        runCatching { LlamaNative.nativeLoadState(handle, path, maxTokens) }.getOrDefault(false)
}

/**
 * Which chat a loaded session's KV cache holds, and how many turns it has run. Only touched under the engine lock.
 *
 * [chatId] is the chat of the last turn that finished, null while a turn runs and for anything that isn't a chat's
 * own transcript: a save goes ahead only while it still names the turn's chat. [lastChat] is the chat of the last
 * turn begun, finished or not, null for a helper prompt: the next turn of another chat (or after a helper) restores
 * its saved state, while the same chat after a Stop or an error keeps what's in memory, which is never older than
 * the state on disk; the bridge's prefix check reads whatever doesn't match.
 */
internal class KvOwner {
    var chatId: String? = null
    var lastChat: String? = null
    var turns: Long = 0
}

/** One turn's part in the cache: what [GgufKvTurns.end] and [GgufKvTurns.save] need from [GgufKvTurns.begin]. */
internal class KvTurn(val owner: KvOwner, val handle: Long, val number: Long, val key: KvKey?, val prefix: List<String>, val epoch: Int)

/** How a turn ended, for whether its state is worth keeping. [cachedTokens] is its prompt plus its reply. */
internal data class KvTurnEnd(val stop: String, val stoppedHot: Boolean, val hasCalls: Boolean, val cachedTokens: Int)

/**
 * When a chat's KV cache is restored and saved (docs/design/llamacpp.md, "KV cache across reopen"). [store] is
 * null when the cache's folder can't be used; everything then runs as without it.
 */
internal class GgufKvTurns(private val store: () -> GgufKvCache?, private val native: LlamaState) {

    /**
     * Bytes per token of a state that came out over the cap, by model and context ([KvKey] without its chat), so
     * a chat at least that long isn't written again every turn only to be thrown away.
     */
    private val oversized = ConcurrentHashMap<KvKey, Double>()

    /**
     * Before a turn, under the engine lock: when the session's last turn was another chat's or a helper's (or there
     * was none), [key]'s saved state is loaded, so the bridge's prefix check finds the transcript already read. Not while memory is short
     * or the phone is too hot ([backOff]); a failed load deletes the state and the turn reads it all.
     */
    fun begin(owner: KvOwner, handle: Long, key: KvKey?, prefix: List<String>, backOff: Boolean): KvTurn {
        val last = owner.lastChat
        owner.chatId = null
        owner.lastChat = key?.chatId
        owner.turns++
        val epoch = key?.let { store()?.epoch(it.chatId) } ?: 0
        if (key != null && last != key.chatId && !backOff) restore(handle, key, prefix)
        return KvTurn(owner, handle, owner.turns, key, prefix, epoch)
    }

    /** After a turn that finished: the session holds its chat's cache again. True when it's worth saving now. */
    fun end(turn: KvTurn, end: KvTurnEnd, backOff: Boolean): Boolean {
        turn.owner.chatId = turn.key?.chatId
        return turn.key != null && worthSaving(end, backOff)
    }

    /**
     * Saves [turn]'s state, in the background under the engine lock. Skipped when another turn ran since (the
     * cache is no longer this turn's), the disk is nearly full, or [tokens] tokens would come out over the cap
     * going by an earlier save under the same model and context. True when it was kept.
     */
    fun save(turn: KvTurn, tokens: Int): Boolean {
        val key = turn.key
        val cache = store()?.takeIf { it.hasRoom && !predictedOver(it, key, tokens) }
        // Another turn since, or another chat's: the cache is no longer this turn's.
        val current = key != null && turn.owner.turns == turn.number && turn.owner.chatId == key.chatId
        if (key == null || !current || cache == null) return false
        val scratch = cache.scratchFile(key.chatId)
        val bytes = native.save(turn.handle, scratch.path)
        if (bytes > cache.capBytes && tokens > 0) oversized[key.copy(chatId = "")] = bytes.toDouble() / tokens
        return cache.commit(key, turn.prefix, tokens, scratch, bytes, turn.epoch)
    }

    private fun predictedOver(cache: GgufKvCache, key: KvKey?, tokens: Int): Boolean {
        val perToken = key?.let { oversized[it.copy(chatId = "")] } ?: return false
        return tokens * perToken > cache.capBytes
    }

    private fun restore(handle: Long, key: KvKey, prefix: List<String>) {
        val cache = store() ?: return
        val state = cache.find(key, prefix) ?: return
        if (native.load(handle, state.path, key.contextTokens)) cache.touch(key.chatId) else cache.invalidate(key.chatId)
    }

    companion object {
        /** A shorter chat reads again in a second or two: not worth hundreds of megabytes on disk. */
        const val MIN_TOKENS = 256

        /** Stops after which the cache holds exactly the prompt and the reply ("context": a full window isn't reused). */
        private val SAVED_STOPS = setOf("eos", "length")

        /**
         * Whether a finished turn's state is saved: a whole reply, long enough, and not one with tool calls (the
         * agent's next step follows at once and would wait for the save; the step that ends the run is saved).
         */
        fun worthSaving(end: KvTurnEnd, backOff: Boolean): Boolean =
            !backOff && !end.stoppedHot && !end.hasCalls && end.stop in SAVED_STOPS && end.cachedTokens >= MIN_TOKENS

        /** Memory is short or the phone is at the heat that stops replies: no extra disk or memory work then. */
        fun backOff(state: DeviceState): Boolean = state.lowMemory || PowerPolicy.stopLocalGeneration(state)
    }
}
