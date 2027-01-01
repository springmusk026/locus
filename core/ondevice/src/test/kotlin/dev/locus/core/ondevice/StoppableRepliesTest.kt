package dev.locus.core.ondevice

import dev.locus.core.llm.LlmErrorText.Kind
import dev.locus.core.llm.LlmException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A reply whose native call never returns, on virtual time: a pretend engine that ignores Stop, as a hanging call does. */
@OptIn(ExperimentalCoroutinesApi::class)
class StoppableRepliesTest {
    private val engine = Mutex()
    private val loading = MutableStateFlow(false)
    private var leftBehind = 0

    private fun TestScope.replies() = StoppableReplies(backgroundScope, loading, onLeft = { leftBehind++ })

    /** A reply that says "Hi" and then hangs until [returns], whatever its chat does. */
    private fun hanging(returns: CompletableDeferred<Unit>): Flow<String> = flow {
        engine.withLock {
            emit("Hi")
            withContext(NonCancellable) { returns.await() }
        }
    }

    private fun answering(text: String): Flow<String> = flow { engine.withLock { emit(text) } }

    private fun TestScope.passes(time: Duration) {
        advanceTimeBy(time)
        runCurrent()
    }

    @Test
    fun `a reply passes through whole, and its failure is the engine's own`() = runTest {
        val replies = replies()
        assertEquals((1..500).toList(), replies.of(flow { repeat(500) { emit(it + 1) } }).toList())
        val failure = LlmException("engine failed")
        assertSame(failure, assertFailsWith<LlmException> { replies.of(flow<Int> { throw failure }).toList() })
        assertEquals(0L, currentTime)
        assertEquals(0, leftBehind)
    }

    @Test
    fun `stop frees the chat although the engine hangs`() = runTest {
        val returns = CompletableDeferred<Unit>()
        val run = launch { replies().of(hanging(returns)).collect {} }
        passes(10.minutes)
        run.cancel()
        passes(StoppableReplies.LET_GO_AFTER - 1.seconds)
        assertFalse(run.isCompleted, "the engine has a moment to let go")
        passes(1.seconds)
        assertTrue(run.isCompleted)
        assertEquals(1, leftBehind)
        returns.complete(Unit)
    }

    @Test
    fun `an engine that lets go at once isn't left behind`() = runTest {
        val replies = replies()
        val run = launch { replies.of(flow { engine.withLock { emit("Hi"); awaitCancellation() } }).collect {} }
        runCurrent()
        run.cancel()
        runCurrent()
        assertTrue(run.isCompleted)
        assertEquals(0, leftBehind)
        assertEquals(listOf("next"), replies.of(answering("next")).toList())
    }

    @Test
    fun `a later reply waits for a stopped one as long as it may be reading, and is then refused`() = runTest {
        val replies = replies()
        val returns = CompletableDeferred<Unit>()
        val first = launch { replies.of(hanging(returns)).collect {} }
        runCurrent()
        first.cancel()
        passes(StoppableReplies.LET_GO_AFTER)
        val queued = async { runCatching { replies.of(answering("next")).toList() } }
        passes(StoppableReplies.STUCK_AFTER - 1.seconds)
        assertFalse(queued.isCompleted)
        passes(1.seconds)
        assertEquals(Kind.MODEL_NOT_RESPONDING, (queued.await().exceptionOrNull() as LlmException).text?.kind)
        // At once from then on.
        val before = currentTime
        assertFailsWith<LlmException> { replies.of(flowOf("another")).toList() }
        assertEquals(before, currentTime)

        // The call returned after all: the engine is free again.
        returns.complete(Unit)
        runCurrent()
        assertEquals(listOf("again"), replies.of(answering("again")).toList())
    }

    @Test
    fun `a stopped one that lets go late hands the engine on`() = runTest {
        val replies = replies()
        val returns = CompletableDeferred<Unit>()
        val first = launch { replies.of(hanging(returns)).collect {} }
        runCurrent()
        first.cancel()
        passes(StoppableReplies.LET_GO_AFTER)
        val queued = async { replies.of(answering("next")).toList() }
        passes(30.seconds)
        returns.complete(Unit)
        assertEquals(listOf("next"), queued.await())
        passes(StoppableReplies.STUCK_AFTER)
        assertEquals(listOf("more"), replies.of(answering("more")).toList())
    }

    @Test
    fun `a model that is still loading isn't taken for one that hangs`() = runTest {
        val replies = replies()
        val loaded = CompletableDeferred<Unit>()
        loading.value = true
        val first = launch { replies.of(hanging(loaded)).collect {} }
        runCurrent()
        first.cancel()
        passes(StoppableReplies.LET_GO_AFTER)
        val queued = async { replies.of(answering("next")).toList() }
        passes(10.minutes)
        assertFalse(queued.isCompleted)
        loading.value = false
        loaded.complete(Unit)
        assertEquals(listOf("next"), queued.await())
    }
}
