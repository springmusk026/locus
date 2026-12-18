package dev.locus.core.ondevice.gguf

import dev.locus.core.llm.ChatRequest
import dev.locus.core.model.DeviceState
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ThermalLevel
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #327: when a chat's saved KV cache is restored before a turn and saved after one, with the bridge faked. */
class GgufKvTurnsTest {
    @get:Rule val temp = TemporaryFolder()

    /** The bridge: records loads and saves, and writes [saveBytes] bytes like llama_state_seq_save_file. */
    private class FakeState : LlamaState {
        val loads = mutableListOf<String>()
        var saves = 0
        var loadSucceeds = true
        var saveBytes = 1_000

        override fun save(handle: Long, path: String): Long {
            saves++
            if (saveBytes <= 0) return 0
            java.io.File(path).writeBytes(ByteArray(saveBytes))
            return saveBytes.toLong()
        }

        override fun load(handle: Long, path: String, maxTokens: Int): Boolean {
            loads += path
            return loadSucceeds
        }
    }

    private val native = FakeState()
    private val cache by lazy { GgufKvCache(temp.root, freeBytes = { Long.MAX_VALUE }) }
    private val turns by lazy { GgufKvTurns({ cache }, native) }

    private fun key(chat: String = "chat-1") = KvKey(chat, "/models/m.gguf", 1_000L, 2_000L, 16_384, 512)

    private val prefix = KvPrefix.of("", listOf("system", "hello"))
    private val done = KvTurnEnd(stop = "eos", stoppedHot = false, hasCalls = false, cachedTokens = 2_000)

    /** One whole turn of [chat] on [owner] that finishes with [end], saved if worth it. */
    private fun turn(owner: KvOwner, chat: String? = "chat-1", end: KvTurnEnd = done, backOff: Boolean = false): Boolean {
        val t = turns.begin(owner, 1L, chat?.let(::key), if (chat == null) emptyList() else prefix, backOff)
        return turns.end(t, end, backOff) && turns.save(t, end.cachedTokens)
    }

    @Test
    fun `a chat opened again in a new session loads its saved state once`() {
        assertTrue(turn(KvOwner()), "saved after the first session's turn")
        val session = KvOwner()
        turn(session)
        assertEquals(1, native.loads.size)
        // The next turns of the same chat find its cache already in memory.
        turn(session)
        turn(session)
        assertEquals(1, native.loads.size)
    }

    @Test
    fun `another chat or a helper prompt in between makes the chat load its state again`() {
        val session = KvOwner()
        turn(session, "chat-1")
        turn(session, "chat-2")
        turn(session, "chat-1")
        assertEquals(1, native.loads.size, "chat-1 had a state when it came back")
        turn(session, chat = null)
        turn(session, "chat-1")
        assertEquals(2, native.loads.size)
    }

    @Test
    fun `the same chat after a turn that didn't finish keeps its cache in memory`() {
        assertTrue(turn(KvOwner()))
        val session = KvOwner()
        turn(session)
        assertEquals(1, native.loads.size)
        // Stopped or failed: begin without end. The cache in memory is newer than the state on disk.
        turns.begin(session, 1L, key(), prefix, backOff = false)
        turn(session)
        assertEquals(1, native.loads.size, "not loaded over the cache in memory")
        // A helper prompt in between, finished or not, replaces the cache: the chat loads its state again.
        turns.begin(session, 1L, null, emptyList(), backOff = false)
        turn(session)
        assertEquals(2, native.loads.size)
    }

    @Test
    fun `a failed load deletes the state and the turn reads the transcript`() {
        assertTrue(turn(KvOwner()))
        native.loadSucceeds = false
        val session = KvOwner()
        turns.begin(session, 1L, key(), prefix, backOff = false)
        assertNull(cache.find(key(), prefix))
        assertEquals(emptyList(), temp.root.listFiles().orEmpty().toList())
    }

    @Test
    fun `nothing is loaded or saved while memory is short or the phone is too hot`() {
        assertTrue(turn(KvOwner()))
        assertFalse(turn(KvOwner(), backOff = true))
        assertEquals(0, native.loads.size)
        assertTrue(GgufKvTurns.backOff(DeviceState(lowMemory = true)))
        assertTrue(GgufKvTurns.backOff(DeviceState(thermal = ThermalLevel.CRITICAL)))
        assertFalse(GgufKvTurns.backOff(DeviceState(thermal = ThermalLevel.SEVERE)))
        assertFalse(GgufKvTurns.backOff(DeviceState()))
    }

    @Test
    fun `only a whole long enough reply without tool calls is saved`() {
        assertTrue(GgufKvTurns.worthSaving(done, backOff = false))
        assertTrue(GgufKvTurns.worthSaving(done.copy(stop = "length"), backOff = false), "cut at the output cap: the cache is still exact")
        assertFalse(GgufKvTurns.worthSaving(done.copy(stop = "cancelled"), backOff = false))
        assertFalse(GgufKvTurns.worthSaving(done.copy(stop = "error"), backOff = false))
        assertFalse(GgufKvTurns.worthSaving(done.copy(stop = "context"), backOff = false))
        assertFalse(GgufKvTurns.worthSaving(done.copy(stoppedHot = true, stop = "cancelled"), backOff = false))
        assertFalse(GgufKvTurns.worthSaving(done.copy(hasCalls = true), backOff = false))
        assertFalse(GgufKvTurns.worthSaving(done.copy(cachedTokens = GgufKvTurns.MIN_TOKENS - 1), backOff = false))
        assertTrue(GgufKvTurns.worthSaving(done.copy(cachedTokens = GgufKvTurns.MIN_TOKENS), backOff = false))
        assertFalse(GgufKvTurns.worthSaving(done, backOff = true))

        assertFalse(turn(KvOwner(), end = done.copy(hasCalls = true)))
        assertFalse(turn(KvOwner(), chat = null), "a helper prompt keeps nothing")
        assertEquals(0, native.saves)
    }

    @Test
    fun `a save after another turn ran is skipped`() {
        val session = KvOwner()
        val first = turns.begin(session, 1L, key(), prefix, backOff = false)
        assertTrue(turns.end(first, done, backOff = false))
        // The next message started before the background save got the lock.
        val second = turns.begin(session, 1L, key(), prefix, backOff = false)
        assertFalse(turns.save(first, 2_000))
        assertTrue(turns.end(second, done, backOff = false))
        assertTrue(turns.save(second, 2_000))
        assertEquals(1, native.saves)
    }

    @Test
    fun `a failed native save or a full disk keeps nothing`() {
        native.saveBytes = 0
        assertFalse(turn(KvOwner()))
        assertEquals(emptyList(), temp.root.listFiles().orEmpty().map { it.name })

        native.saveBytes = 1_000
        val full = GgufKvTurns({ GgufKvCache(temp.root, freeBytes = { 0L }) }, native)
        val t = full.begin(KvOwner(), 1L, key(), prefix, backOff = false)
        assertTrue(full.end(t, done, backOff = false))
        assertFalse(full.save(t, 2_000))
        assertEquals(1, native.saves, "not even attempted")
    }

    @Test
    fun `a save predicted over the cap by an earlier one isn't written again`() {
        val small = GgufKvTurns({ GgufKvCache(temp.root, capBytes = 5_000, freeBytes = { Long.MAX_VALUE }) }, native)
        fun turn(chat: String, tokens: Int): Boolean {
            val t = small.begin(KvOwner(), 1L, key(chat), prefix, backOff = false)
            return small.end(t, done.copy(cachedTokens = tokens), backOff = false) && small.save(t, tokens)
        }
        native.saveBytes = 10_000
        assertFalse(turn("chat-1", tokens = 2_000), "5 bytes a token: over the cap")
        assertEquals(1, native.saves)
        assertFalse(turn("chat-1", tokens = 2_100))
        assertFalse(turn("chat-2", tokens = 1_001), "another chat under the same model and context")
        assertEquals(1, native.saves, "not written again")
        // A chat short enough to fit is still saved.
        native.saveBytes = 2_500
        assertTrue(turn("chat-3", tokens = 500))
        assertEquals(2, native.saves)
    }

    @Test
    fun `no usable folder means no cache, and turns run as before`() {
        val none = GgufKvTurns({ null }, native)
        val t = none.begin(KvOwner(), 1L, key(), prefix, backOff = false)
        assertTrue(none.end(t, done, backOff = false))
        assertFalse(none.save(t, 2_000))
        assertEquals(0, native.loads.size + native.saves)
    }

    @Test
    fun `the prefix follows the request's messages, and a longer transcript still shares it`() {
        fun msg(role: Role, text: String) = Message(text, "c", role, listOf(Part.Text(text)), 0)
        val history = listOf(msg(Role.USER, "hi"), msg(Role.ASSISTANT, "hello"))
        val before = KvPrefix.of(ChatRequest("S", history, emptyList()), withTools = true)
        val after = KvPrefix.of(ChatRequest("S", history + msg(Role.USER, "more"), emptyList()), withTools = true)
        assertEquals(before.size, KvPrefix.shared(before, after))
        assertTrue(KvPrefix.usable(before, after))
        val edited = KvPrefix.of(ChatRequest("S", listOf(msg(Role.USER, "changed")), emptyList()), withTools = true)
        assertEquals(2, KvPrefix.shared(before, edited), "tools and system prompt")
        val otherSystem = KvPrefix.of(ChatRequest("T", history, emptyList()), withTools = true)
        assertFalse(KvPrefix.usable(before, otherSystem))
        assertNotEquals(before, otherSystem)
    }
}
