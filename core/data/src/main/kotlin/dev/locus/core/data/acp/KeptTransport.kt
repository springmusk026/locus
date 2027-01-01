package dev.locus.core.data.acp

import dev.locus.core.remote.SshRefusedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** One connection attached to a kept run: the channel [KeptScripts.attach] runs on. */
internal interface KeptChannel {
    val stdout: ReceiveChannel<ByteArray>
    val stderr: ReceiveChannel<ByteArray>
    suspend fun write(bytes: ByteArray)

    /** A round trip to the machine. */
    suspend fun alive(): Boolean

    /** Once [stdout] ended: whether the script ended by itself, rather than the connection. */
    suspend fun exited(): Boolean

    /** Stops the run over this connection ([KeptScripts.stop]); false when some of it may still run. */
    suspend fun stopRun(): Boolean
}

/** The machine a kept run is on. */
internal fun interface KeptMachine {
    /** Connects and attaches to the run's output from byte [from] on, for as long as [use] runs. Throws as [dev.locus.core.remote.SshService.withClient] does. */
    suspend fun attach(from: Long, use: suspend (KeptChannel) -> Unit)
}

/** The times of [KeptTransport]; [now] is a clock in milliseconds that only goes forward. */
data class KeptTimings(
    /** The pauses between attempts to attach again, after the first one at once; the last one repeats. */
    val pauses: List<Duration> = listOf(1.seconds, 2.seconds, 4.seconds, 8.seconds, 15.seconds, 30.seconds, 60.seconds, 120.seconds),
    /** A connection that held this long is tried again at once when it drops. */
    val steady: Duration = 10.seconds,
    /** How often a running turn tells the machine that the phone is there. */
    val beat: Duration = 1.minutes,
    /** How long stopping the run may take over the connection there is. */
    val stop: Duration = 12.seconds,
    /** How long [KeptLink.still] waits for the line being applied. */
    val settle: Duration = 5.seconds,
    /** How long Locus tries by itself: the user's limit for the machine ([KeptLimits.away]). */
    val limit: Duration = 4.hours,
    val now: () -> Long = { System.nanoTime() / NANOS_PER_MS },
) {
    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}

/** Why the machine stopped a kept agent by itself. */
enum class KeptStop { LIMIT, DISK }

/** [KeptLink.still]: [run] is the run [value] belongs to; null while a turn is [running] means that it can't be attached to from here. */
class KeptMoment<T>(val value: T, val run: KeptRun?, val running: Boolean)

/** What a chat's session needs of a kept agent beyond [AcpTransport]. */
interface KeptLink {
    /** Whether a turn runs on the machine while there's no connection to it; Locus is trying to attach again. */
    val away: StateFlow<Boolean>

    /** Set when Locus stopped trying and the agent may still work: the run is to be saved, and attached to later. */
    val parked: ExternalProblem?

    /** Why the machine stopped the agent, once it did. */
    val stopped: KeptStop?

    /** How long the agent goes on with no phone. */
    val limit: Duration

    /** Called before a line goes to the agent while a turn runs: what was sent is saved first. */
    var save: suspend () -> Unit

    /** Tries to attach now instead of after the pause. */
    fun tryNow()

    /** What [take] gives together with the run at that very moment, no line from the agent half applied. */
    suspend fun <T> still(take: () -> T): KeptMoment<T>

    /** The agent's answer to `initialize`, kept with the run. */
    fun greeted(info: String)
}

/**
 * An agent on an SSH machine that outlives the connection (docs/design/external-agents.md, "Keeping the turn alive"): the
 * agent's lines come from its output file and the lines to it go numbered through [KeptScripts]' feeder, so a new
 * connection goes on where the last one ended, each line once, both ways. While a turn runs a dropped connection isn't
 * this transport's end: [keepUp] attaches again. With no turn running it ends as any other SSH connection does.
 */
// The transport and the link are two sides of one connection's state; the wire and the ledger are apart already.
@Suppress("TooManyFunctions")
internal class KeptTransport(
    private val machine: KeptMachine,
    saved: KeptRun,
    private val timings: KeptTimings,
    private val switches: StateFlow<Long>,
    /** The run couldn't be stopped over this connection (or there's none): to be stopped as soon as the machine can be reached. */
    private val orphaned: suspend () -> Unit,
) : AcpTransport, KeptLink {
    private val ledger = KeptLedger(saved)
    private val lines = LineQueue<Taken>()
    private val again = Channel<Unit>(Channel.CONFLATED)
    private val tail = TextTail()
    private val isAway = MutableStateFlow(false)
    override val away: StateFlow<Boolean> = isAway

    @Volatile private var wire: KeptWire? = null
    @Volatile private var end: AcpEnd? = null
    @Volatile private var closed = false

    /** The connection ended with a turn over here that the machine still takes for running: the agent would go on to its limit. */
    @Volatile private var left = false

    /** [close] is done with the connection it stops the run over. */
    private val released = CompletableDeferred<Unit>()
    @Volatile override var parked: ExternalProblem? = null
        private set
    @Volatile override var stopped: KeptStop? = null
        private set
    @Volatile override var save: suspend () -> Unit = {}
    override val limit: Duration get() = timings.limit
    override val kept: KeptLink get() = this
    override val program: RemoteProgram? get() = ledger.program

    /** A line of the agent's with the byte its line break ends at; one asked before Locus was ended comes again with none. */
    class Taken(val line: String, val end: Long?)

    /** The requests a saved run left open come first, as they came: they're asked again. */
    private val open = ArrayDeque(saved.asks)

    // [still] waits for the reader to be done with its line, and holds it before the next one.
    private val hold = Mutex()
    private val applying = MutableStateFlow(false)
    private var last: Long? = null

    /** When the connection there is (or was last) attached; null: it never got that far. */
    @Volatile private var upAt: Long? = null

    override suspend fun readLine(): String? {
        last?.let(ledger::took)
        last = null
        applying.value = false
        val next = open.removeFirstOrNull()?.let { Taken(it, null) } ?: lines.take() ?: return null
        hold.withLock {
            applying.value = true
            last = next.end
        }
        return next.line
    }

    override suspend fun <T> still(take: () -> T): KeptMoment<T> = hold.withLock {
        // A reader that was cancelled with a line half applied never gets done: then there's nothing to attach to.
        val quiet = withTimeoutOrNull(timings.settle) { applying.first { !it } } != null
        val run = ledger.snapshot().takeIf { it.turn > 0 && !closed }
        KeptMoment(take(), run.takeIf { quiet }, running = run != null)
    }

    override suspend fun writeLine(line: String) = write { ledger.add(asciiJson(line)) }

    override fun asked(key: String, line: String) {
        if (end == null) ledger.asked(key, line)
    }

    override suspend fun answer(key: String, line: String) = write { ledger.answered(key, asciiJson(line)) }

    private fun write(enter: () -> Unit) {
        if (end != null) throw java.io.IOException("The agent's connection ended.")
        enter()
        wire?.wake()
    }

    override fun turn(id: Long?) {
        if (end != null) return
        ledger.change { it.copy(turn = id ?: 0) }
        wire?.wake()
    }

    override fun greeted(info: String) = ledger.change { it.copy(info = info) }

    override fun tryNow() {
        again.trySend(Unit)
    }

    override suspend fun alive(): Boolean = try {
        // With no connection there's nothing to ask: [keepUp] is at it already.
        wire?.channel?.alive() ?: true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    override suspend fun drop(reason: String) {
        wire?.cut(reason)
    }

    override fun stderrTail(): String = tail.text()

    override fun ended(): AcpEnd? = if (closed) AcpEnd.Stopped else end

    /** Stops the agent on the machine: now over the connection there is, else once there is one ([orphaned]), without waiting for it. */
    override suspend fun close() {
        if (closed) return
        closed = true
        val over = end != null && parked == null
        end = end ?: AcpEnd.Stopped
        lines.stop()
        isAway.value = false
        again.trySend(Unit)
        if (over) {
            if (left) orphaned()
            return
        }
        val up = wire
        val gone = up != null && withTimeoutOrNull(timings.stop) { quietly { up.channel.stopRun() } } == true
        released.complete(Unit)
        up?.cut("closed")
        if (!gone) orphaned()
    }

    /** Uses [channel] until it, or the agent, ends. */
    suspend fun serve(channel: KeptChannel) {
        if (end != null) return
        val using = KeptWire(channel, ledger, tail, timings.beat, save = { save() }, up = { upAt = timings.now(); isAway.value = false }, deliver = { lines.put(it) })
        wire = using
        val how = try {
            using.run()
        } finally {
            wire = if (closed) wire else null
        }
        if (closed) withTimeoutOrNull(timings.stop) { released.await() }
        if (how is KeptWire.How.Dropped || end != null) return
        // The agent ended, or there's nothing to attach to: its folder isn't needed any more.
        withTimeoutOrNull(timings.stop) { quietly { channel.stopRun() } }
        if (how is KeptWire.How.Ended) stopped = STOPS[how.why]
        finish(if (how is KeptWire.How.Ended && how.why == EXITED) AcpEnd.Exited(how.code) else AcpEnd.Disconnected(how.reason))
    }

    /** After a connection ended: attaches again for as long as a turn runs, until the agent ends, Locus stops it, or it's no use. */
    suspend fun keepUp() {
        var since: Long? = null
        var pause = 0
        while (end == null) {
            val began = timings.now()
            val held = when {
                ledger.turn == 0L -> { left = ledger.told > 0; finish(AcpEnd.Disconnected("connection lost")); 0L }
                began - (since ?: began.also { since = it }) > timings.limit.inWholeMilliseconds -> { park(ExternalProblem.SshAway(null)); 0L }
                else -> { isAway.value = true; attached() }
            }
            if (held > 0) since = null
            pause = when {
                held >= timings.steady.inWholeMilliseconds -> 0
                end != null || ledger.turn == 0L -> pause
                waited(timings.pauses[pause]) -> 0
                else -> (pause + 1).coerceAtMost(timings.pauses.lastIndex)
            }
        }
    }

    /** One connection; how long it was attached, in milliseconds (0: it wasn't). */
    private suspend fun attached(): Long {
        upAt = null
        try {
            machine.attach(ledger.queued) { serve(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SshRefusedException) {
            park(ExternalProblem.SshAway(e.message.orEmpty()))
        } catch (_: Exception) {
            // The machine can't be reached, or the connection broke: the next attempt.
        }
        return upAt?.let { (timings.now() - it).coerceAtLeast(1) } ?: 0
    }

    /** Waits [pause], or until the phone switched networks or the user wants it now (true). */
    private suspend fun waited(pause: Duration): Boolean {
        val seen = switches.value
        val now = flow { emit(again.receive()) }
        val switched = flow { switches.first { it != seen }; emit(Unit) }
        return withTimeoutOrNull(pause) { merge(now, switched).first() } != null
    }

    private fun park(problem: ExternalProblem) {
        if (end != null) return
        parked = problem
        finish(AcpEnd.Disconnected("connection lost"))
    }

    private fun finish(how: AcpEnd) {
        if (end == null) end = how
        lines.end()
        isAway.value = false
    }

    private suspend fun quietly(block: suspend () -> Boolean): Boolean = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    private companion object {
        const val EXITED = "exit"
        val STOPS = mapOf("limit" to KeptStop.LIMIT, "disk" to KeptStop.DISK)
    }
}

/**
 * One connection of a [KeptTransport]: reads the agent's output from where the last one ended, says what the machine
 * confirmed, and writes the lines it hasn't.
 */
internal class KeptWire(
    val channel: KeptChannel,
    private val ledger: KeptLedger,
    private val tail: TextTail,
    private val beat: Duration,
    private val save: suspend () -> Unit,
    /** Attached: the run is there and its output comes. */
    private val up: () -> Unit,
    private val deliver: suspend (KeptTransport.Taken) -> Unit,
) {
    /** How the connection ended. */
    sealed interface How {
        val reason: String

        /** The connection went; the agent may go on. */
        data class Dropped(override val reason: String) : How

        /** The agent ended with [code] ([why]), and all it wrote was read. */
        data class Ended(val code: Int, val why: String) : How {
            override val reason: String get() = "the agent was stopped on the machine ($why)"
        }

        /** The run isn't there, or isn't the one Locus knows. */
        data object Unfit : How {
            override val reason: String get() = "the agent isn't there any more"
        }
    }

    private val how = CompletableDeferred<How>()
    private val wakes = Channel<Unit>(Channel.CONFLATED)
    private val attached = CompletableDeferred<Long>()

    /** Bytes of the output read and handed on so far, counted from its start; and, once the agent ended, all there is. */
    @Volatile private var read = ledger.queued
    @Volatile private var total: Pair<Long, How>? = null

    fun wake() {
        wakes.trySend(Unit)
    }

    fun cut(reason: String) {
        how.complete(How.Dropped(reason))
    }

    suspend fun run(): How = coroutineScope {
        launch { guarded { output() } }
        launch { guarded { control(channel.stderr) } }
        launch { guarded { input() } }
        how.await().also { coroutineContext.cancelChildren() }
    }

    private suspend fun output() {
        val head = ByteArrayOutputStream()
        val start = ledger.queued
        val assembler = LineAssembler()
        val whole = ArrayList<KeptTransport.Taken>()
        for (chunk in channel.stdout) {
            var from = 0
            if (!attached.isCompleted) {
                val before = head.size()
                head.write(chunk)
                val after = attach(head.toByteArray()) ?: continue
                from = after - before
            }
            assembler.feed(chunk, from, chunk.size - from) { whole += KeptTransport.Taken(it, start + assembler.consumed) }
            handOn(whole)
            read += chunk.size - from
            finished()
        }
        how.complete(if (!attached.isCompleted && channel.exited()) How.Unfit else How.Dropped("connection lost"))
    }

    /** The bytes in [head] up to the output, once the script's own line is there ([KeptScripts.ATTACHED]); null before. What a login shell prints first is skipped. */
    private fun attach(head: ByteArray): Int? {
        val text = String(head, Charsets.ISO_8859_1)
        val at = if (text.startsWith(KeptScripts.ATTACHED)) 0 else text.indexOf("\n" + KeptScripts.ATTACHED).let { if (it < 0) -1 else it + 1 }
        val line = if (at < 0) -1 else text.indexOf('\n', at)
        if (line < 0) return null
        val said = text.substring(at, line).removePrefix(KeptScripts.ATTACHED).trim().split(' ')
        val got = said.getOrNull(1)?.toLongOrNull()
        if (said.first() == ledger.run && got != null && ledger.confirmed(got)) {
            tail.clear()
            attached.complete(got)
            up()
        } else {
            how.complete(How.Unfit)
        }
        return line + 1
    }

    /** Each line once: cutting this connection waits for the line being handed on, and the next connection starts after it. */
    private suspend fun handOn(whole: MutableList<KeptTransport.Taken>) {
        for (line in whole) {
            if (how.isCompleted) break
            val program = line.line.takeIf { ledger.program == null && it.startsWith(RemoteProgram.MARK) }?.let(RemoteProgram::parse)
            if (program != null) ledger.change { it.copy(pid = program.pid, start = program.start) }
            withContext(NonCancellable) {
                if (program == null) deliver(line)
                ledger.queued = line.end ?: ledger.queued
            }
        }
        whole.clear()
    }

    private fun finished() {
        val (size, end) = total ?: return
        if (read >= size) how.complete(end)
    }

    /** The script's own lines on stderr; everything else there is the agent's, also what stands before one when the agent ended no line. */
    private suspend fun control(stderr: ReceiveChannel<ByteArray>) {
        val own = KeptScripts.SAYS + ledger.run + " "
        val assembler = LineAssembler()
        val said = ArrayList<String>()
        for (chunk in stderr) {
            assembler.feed(chunk) { said += it }
            for (line in said) {
                val at = line.indexOf(own)
                if (at != 0) tail.append((if (at < 0) line else line.substring(0, at)) + "\n")
                if (at >= 0) heard(line.substring(at + own.length).trim().split(' '))
            }
            said.clear()
        }
        assembler.finish { tail.append(it) }
    }

    private fun heard(words: List<String>) {
        when (words.first()) {
            "got" -> words.getOrNull(1)?.toLongOrNull()?.let(ledger::confirmed)
            "end" -> if (words.size == END_WORDS) {
                total = (words[END_WORDS - 1].toLongOrNull() ?: 0) to How.Ended(words[1].toIntOrNull() ?: -1, words[2])
                finished()
            }
        }
    }

    private suspend fun input() {
        var last = attached.await()
        var told: Long? = null
        channel.line("h")
        while (true) {
            val turn = ledger.turn
            val lines = ledger.after(last)
            if (turn != told) {
                // Before a turn's start is sent, after its end is: a drop in between counts as running.
                if (turn > 0) ledger.told = turn
                channel.line("t $turn ${ledger.queued}")
                ledger.told = turn
            }
            told = turn
            if (lines.isNotEmpty() && turn > 0) save()
            for ((seq, line) in lines) {
                channel.line("$seq ${line.length} $line")
                last = seq
            }
            if (lines.isEmpty() && withTimeoutOrNull(if (turn > 0) beat else Duration.INFINITE) { wakes.receive() } == null) channel.line("h")
        }
    }

    private companion object {
        /** `end <code> <why> <size>`. */
        const val END_WORDS = 4
    }
}

private suspend fun KeptChannel.line(line: String) = write((line + "\n").toByteArray(Charsets.US_ASCII))

private suspend fun KeptWire.guarded(block: suspend () -> Unit) {
    // runCatching: the channel fails with sshlib's and ktor's own exceptions, and any of them ends the connection.
    val failure = runCatching { block() }.exceptionOrNull() ?: return
    if (failure is CancellationException) throw failure
    cut(failure.message ?: "connection lost")
}
