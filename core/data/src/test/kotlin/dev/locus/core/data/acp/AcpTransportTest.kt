package dev.locus.core.data.acp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The agent's stdout lines wait in a bounded queue: an agent that floods them can't grow Locus's memory without limit. */
class AcpTransportTest {
    @Test
    fun `an SSH agent's lines stop being taken while nobody reads them, and none is lost`() = runTest {
        val stdout = Channel<ByteArray>()
        val taken = AtomicInteger()
        backgroundScope.launch {
            repeat(LINES) { i ->
                stdout.send("""{"n":$i}""".plus("\n").toByteArray())
                taken.incrementAndGet()
            }
            stdout.close()
        }
        val transport = ChannelTransport(stdout, Channel(), write = {}, stop = {}, exit = { null }, scope = backgroundScope)
        runCurrent()
        // Unbounded before: all 10,000 lines were taken into memory at once. Now the queue holds a few and waits.
        println("lines taken with no reader: ${taken.get()}")
        assertTrue(taken.get() <= StreamTransport.QUEUED_LINES + 2, "lines taken: ${taken.get()}")
        val read = (0 until LINES).map { transport.readLine() }
        assertEquals((0 until LINES).map { """{"n":$it}""" }, read)
        assertEquals(null, transport.readLine())
    }

    @Test
    fun `a local agent's stdout is read no further ahead than the queue holds, in order`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // Ten lines per read, as a busy agent's pipe gives them.
            val produced = AtomicInteger()
            val input = object : InputStream() {
                private var pending = ByteArray(0)
                private var at = 0
                override fun read(): Int = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (at == pending.size) {
                        val from = produced.get()
                        if (from >= LINES) return -1
                        pending = (from until from + PER_READ).joinToString("") { """{"n":$it}""" + "\n" }.toByteArray()
                        at = 0
                        produced.addAndGet(PER_READ)
                    }
                    val n = minOf(len, pending.size - at)
                    System.arraycopy(pending, at, b, off, n)
                    at += n
                    return n
                }
            }
            val process = object : dev.locus.core.data.mcp.StdioProcess {
                override val stdin = java.io.ByteArrayOutputStream()
                override val stdout = input
                override val stderr = java.io.ByteArrayInputStream(ByteArray(0))
                override val isAlive = false
                override val exitCode: Int? = 0
                override suspend fun stop() = Unit
            }
            val transport = StreamTransport(process, scope)
            var ahead = 0
            withTimeout(10_000) {
                for (i in 0 until LINES) {
                    assertEquals("""{"n":$i}""", transport.readLine())
                    ahead = maxOf(ahead, produced.get() - (i + 1))
                }
                assertEquals(null, transport.readLine())
            }
            println("local stdout read ahead of the reader by at most $ahead lines")
            assertTrue(ahead <= StreamTransport.QUEUED_LINES + 2 * PER_READ, "read ahead: $ahead")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `after close an SSH agent's output is still taken to its end, its lines dropped`() = runTest {
        val stdout = Channel<ByteArray>()
        val taken = AtomicInteger()
        backgroundScope.launch {
            repeat(LINES) { i ->
                stdout.send("""{"n":$i}""".plus("\n").toByteArray())
                taken.incrementAndGet()
            }
            stdout.close()
        }
        val transport = ChannelTransport(stdout, Channel(), write = {}, stop = {}, exit = { null }, scope = backgroundScope)
        runCurrent()
        assertEquals("""{"n":0}""", transport.readLine())
        // The queue is full and its pump waits; Locus stops the agent, which goes on writing its last words.
        transport.close()
        runCurrent()
        assertEquals(LINES, taken.get(), "the channel was read to its end")
    }

    @Test
    fun `after close a local agent's stdout is read to its end, so the agent never blocks on a full pipe`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val produced = AtomicInteger()
            val eof = kotlinx.coroutines.CompletableDeferred<Unit>()
            val input = object : InputStream() {
                private var pending = ByteArray(0)
                private var at = 0
                override fun read(): Int = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (at == pending.size) {
                        val from = produced.get()
                        if (from >= LINES) return -1.also { eof.complete(Unit) }
                        pending = (from until from + PER_READ).joinToString("") { """{"n":$it}""" + "\n" }.toByteArray()
                        at = 0
                        produced.addAndGet(PER_READ)
                    }
                    val n = minOf(len, pending.size - at)
                    System.arraycopy(pending, at, b, off, n)
                    at += n
                    return n
                }
            }
            val process = object : dev.locus.core.data.mcp.StdioProcess {
                override val stdin = java.io.ByteArrayOutputStream()
                override val stdout = input
                override val stderr = java.io.ByteArrayInputStream(ByteArray(0))
                override val isAlive = true
                override val exitCode: Int? = null
                override suspend fun stop() = Unit
            }
            val transport = StreamTransport(process, scope)
            withTimeout(10_000) {
                assertEquals("""{"n":0}""", transport.readLine())
                transport.close()
                eof.await()
            }
            assertEquals(LINES, produced.get())
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val LINES = 10_000
        const val PER_READ = 10
    }
}
