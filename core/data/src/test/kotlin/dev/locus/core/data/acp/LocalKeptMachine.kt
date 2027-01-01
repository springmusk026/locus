package dev.locus.core.data.acp

import dev.locus.core.data.remote.BriskSleep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * A machine that keeps an agent ([KeptScripts]) without SSH: the real scripts, run by this machine's `sh` with [home] as
 * HOME, over connections a test can cut after any number of bytes, either way ([cuts]). Its pauses are short ([BriskSleep]).
 */
internal class LocalKeptMachine(private val home: File, private val scope: CoroutineScope, private val shell: String = "/bin/sh") : KeptMachine {
    /**
     * How one connection ends: after [out] bytes of the agent's output (the script's own first line isn't counted), or
     * after [input] bytes to the machine, of which those before the cut arrive. [halfOpen]: the machine doesn't notice, and
     * its end of the connection goes on.
     */
    class Cut(val out: Int = Int.MAX_VALUE, val input: Int = Int.MAX_VALUE, val halfOpen: Boolean = false)

    /** The cuts of the next connections, in order; with none left a connection holds. */
    val cuts = ArrayDeque<Cut>()

    @Volatile var reachable = true
    @Volatile var connections = 0
    private val open = CopyOnWriteArrayList<Connection>()
    private val processes = CopyOnWriteArrayList<Process>()
    var chat = "chat-1"
    var run = "run-1"

    /** Folders before the usual ones in the PATH of what runs from now on, each with a `:` after it. */
    @Volatile var path = ""
    private val brisk = BriskSleep.before(File(home, "brisk"))

    val folder get() = File(home, ".locus-jobs/agents/$chat/$run")

    private fun process(script: String): Process = ProcessBuilder(shell, "-c", script).directory(home)
        .apply { environment().apply { clear(); put("HOME", home.path); put("PATH", path + brisk + (System.getenv("PATH") ?: "/usr/bin:/bin")) } }.start().also { processes += it }

    /** What [script] prints. */
    suspend fun sh(script: String): String = withContext(Dispatchers.IO) {
        val p = process(script)
        p.outputStream.close()
        val said = p.inputStream.bufferedReader().readText().trim()
        check(p.waitFor(60, TimeUnit.SECONDS)) { "the script goes on" }
        said
    }

    suspend fun start(command: String, limits: KeptLimits): String = sh(KeptScripts.start(chat, run, command, limits))

    override suspend fun attach(from: Long, use: suspend (KeptChannel) -> Unit) {
        if (!reachable) throw IOException("unreachable")
        connections++
        val c = Connection(process(KeptScripts.attach(chat, run, from)), cuts.removeFirstOrNull() ?: Cut())
        open += c
        try {
            use(c)
        } finally {
            c.drop()
            open -= c
        }
    }

    suspend fun stopRun(): Boolean = reachable && sh(KeptScripts.stop(chat, run)) == KeptScripts.STOPPED

    /** Every connection there is drops now. */
    fun dropAll() = open.forEach { it.drop() }

    fun close() {
        dropAll()
        processes.forEach { it.destroyForcibly() }
    }

    private inner class Connection(private val p: Process, private val cut: Cut) : KeptChannel {
        private val out = Channel<ByteArray>(Channel.UNLIMITED)
        private val err = Channel<ByteArray>(Channel.UNLIMITED)
        private var written = 0
        @Volatile private var dropped = false
        override val stdout: ReceiveChannel<ByteArray> = out
        override val stderr: ReceiveChannel<ByteArray> = err

        init {
            scope.launch(Dispatchers.IO) { pass(p.errorStream, err, Int.MAX_VALUE) }
            scope.launch(Dispatchers.IO) {
                // The script's own line whole, then the agent's output up to the cut.
                val head = p.inputStream.readNBytes(1) + generateSequence { p.inputStream.read() }.takeWhile { it >= 0 && it != '\n'.code }.map { it.toByte() }.toList() + '\n'.code.toByte()
                out.trySend(head)
                pass(p.inputStream, out, cut.out)
                if (cut.out != Int.MAX_VALUE) drop()
            }
        }

        private fun pass(from: InputStream, to: Channel<ByteArray>, most: Int) {
            var left = most
            val chunk = ByteArray(32_768)
            while (left > 0 && !dropped) {
                val n = runCatching { from.read(chunk, 0, minOf(left, chunk.size)) }.getOrDefault(-1)
                if (n < 0) break
                left -= n
                to.trySend(chunk.copyOf(n))
            }
            if (most == Int.MAX_VALUE) to.close()
        }

        fun drop() {
            if (dropped) return
            dropped = true
            out.close()
            err.close()
            // What a server does when it sees the connection go: the program's input ends.
            if (!cut.halfOpen) runCatching { p.outputStream.close() }
        }

        override suspend fun write(bytes: ByteArray) = runInterruptible(Dispatchers.IO) {
            if (dropped) throw IOException("dropped")
            val arrive = minOf(bytes.size, cut.input - written)
            p.outputStream.write(bytes, 0, arrive)
            p.outputStream.flush()
            written += arrive
            if (arrive < bytes.size) {
                drop()
                throw IOException("dropped")
            }
        }

        override suspend fun alive() = !dropped
        override suspend fun exited() = !dropped && withContext(Dispatchers.IO) { p.waitFor(2, TimeUnit.SECONDS) }
        override suspend fun stopRun() = this@LocalKeptMachine.stopRun()
    }
}
