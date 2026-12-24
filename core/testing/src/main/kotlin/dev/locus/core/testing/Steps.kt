package dev.locus.core.testing

import dev.locus.core.model.JvmNoFollowOpener
import dev.locus.core.model.NoFollowOpener
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** How [Steps] stops the work at a step. */
enum class Stop {
    /** The process dies just before the write: neither it nor anything after it happens, no `finally` included. */
    KILLED,

    /** The user stops the work ([Steps.onCancel]) just before the write. The process lives on, and its cleanup may write. */
    CANCELLED,

    /** As [CANCELLED], just after the write was stored: whoever waits for it is told it was cancelled, though it's there. */
    CANCELLED_AFTER,

    /** The write fails and changes nothing (a full disk); the ones after it work. The process lives on. */
    FAILED,
}

/**
 * Counts the writes a piece of work makes, its steps, and stops it at one of them (docs/TESTING.md, "Stopped at every
 * step"). A step is one call of a DAO method that writes ([watch]), one update of a DataStore ([InMemoryDataStore]), or
 * one file write a test sends through [file] or [opener]. Counting starts with [arm], so a test's preparation isn't
 * stopped.
 *
 * A DAO's own `@Transaction` method is one step, although it calls other methods of the same DAO: those calls don't
 * come through here, and they needn't, since SQLite keeps all of a transaction or none of it. [RoomFile] checks that each DAO write really is
 * one transaction, so a method that loses its `@Transaction` is noticed.
 */
class Steps(
    /** The step to stop at, counted from 1; 0 stops at none. */
    val stopAt: Int = 0,
    val how: Stop = Stop.KILLED,
) {
    internal enum class Verdict { GO, CANCEL_THEN_GO, GO_THEN_CANCEL, FAIL, DEAD }

    private val lock = Any()
    private val names = mutableListOf<String>()

    /** The steps taken so far, by name; the last one is the one stopped at, once [stopped]. */
    val taken: List<String> get() = synchronized(lock) { names.toList() }

    /** The step the work was stopped at; null when it wasn't. */
    @Volatile var stopped: String? = null
        private set

    /** False once the process died. [TestProcess] then runs nothing more of it. */
    @Volatile var alive = true
        private set

    @Volatile private var armed = false

    /** Copies what is on the disk at the moment the process dies ([Stop.KILLED]). */
    @Volatile var onKill: () -> Unit = {}

    /** The user's stop for [Stop.CANCELLED] and [Stop.CANCELLED_AFTER]: Stop in the chat, or a cancelled scope. */
    @Volatile var onCancel: () -> Unit = {}

    /** DAO writes running now, for [RoomFile] to tell a write that went round this class. */
    internal val writing = AtomicInteger()
    internal val insideWrite: Boolean get() = writing.get() > 0
    internal val counting: Boolean get() = armed && alive

    /** The one DAO write running now, by name and place in [taken]; null with none, or with several at once. */
    internal val currentWrite: String? get() = synchronized(lock) { if (writing.get() == 1) "${names.lastOrNull()} (step ${names.size})" else null }

    /** Counts (and stops) from here on. */
    fun arm() {
        armed = true
    }

    /** Ends the process now, wherever it is, as a [Stop.KILLED] would. Nothing when it's dead already. */
    fun kill() = synchronized(lock) {
        if (alive) {
            alive = false
            onKill()
        }
    }

    /**
     * Whether [background] writes come late: only once the next DAO write is stored, as when the thread that makes them is
     * behind. A process that dies in between leaves the database ahead of the file.
     */
    @Volatile var lateFiles = false
    private val waiting = ArrayDeque<Pair<String, () -> Unit>>()

    /** [file], for a write the app hands to a background thread, so nobody hears it fail and it may come late ([lateFiles]). */
    fun background(name: String, block: () -> Unit) {
        synchronized(lock) { waiting += name to block }
        if (!lateFiles) catchUp()
    }

    /** Makes the [background] writes that are still waiting, in order. */
    fun catchUp() {
        while (true) {
            val (name, block) = synchronized(lock) { waiting.removeFirstOrNull() } ?: return
            runCatching { file(name, block) }.onFailure { if (it !is IOException) throw it }
        }
    }

    internal fun arrive(name: String): Verdict {
        val verdict = synchronized(lock) {
            when {
                !alive -> Verdict.DEAD
                !armed -> Verdict.GO
                else -> {
                    names += name
                    if (names.size == stopAt) stopHere(name) else Verdict.GO
                }
            }
        }
        if (verdict == Verdict.CANCEL_THEN_GO) onCancel()
        return verdict
    }

    private fun stopHere(name: String): Verdict {
        stopped = name
        return when (how) {
            Stop.KILLED -> Verdict.DEAD.also { kill() }
            Stop.CANCELLED -> Verdict.CANCEL_THEN_GO
            Stop.CANCELLED_AFTER -> Verdict.GO_THEN_CANCEL
            Stop.FAILED -> Verdict.FAIL
        }
    }

    /** [block] as the step [name]. */
    suspend fun <T> write(name: String, block: suspend () -> T): T = when (arrive(name)) {
        Verdict.GO, Verdict.CANCEL_THEN_GO -> block()
        Verdict.GO_THEN_CANCEL -> block().also { onCancel() }
        Verdict.FAIL -> throw IOException(DISK_FULL)
        Verdict.DEAD -> never()
    }

    /** [block], which writes a file without suspending, as the step [name]. Once the process is dead it's left out, silently. */
    fun file(name: String, block: () -> Unit) {
        when (arrive(name)) {
            Verdict.GO, Verdict.CANCEL_THEN_GO -> block()
            Verdict.GO_THEN_CANCEL -> block().also { onCancel() }
            Verdict.FAIL -> throw IOException(DISK_FULL)
            Verdict.DEAD -> Unit
        }
    }

    /**
     * For `NoFollowFiles.opener`: every workspace file opened for writing is a step. [wrote] hears each file whose
     * content was written, for a test that counts how often a tool did its work.
     */
    fun opener(wrote: (Path) -> Unit = {}): NoFollowOpener = object : NoFollowOpener by JvmNoFollowOpener {
        override fun open(path: Path, create: Boolean): NoFollowOpener.Opened {
            val verdict = arrive("workspace file ${path.fileName}")
            if (verdict == Verdict.FAIL || verdict == Verdict.DEAD) throw IOException(DISK_FULL)
            val real = JvmNoFollowOpener.open(path, create)
            return object : NoFollowOpener.Opened by real {
                override fun replaceContent(bytes: ByteArray) = real.replaceContent(bytes).also { wrote(path) }

                override fun close() = real.close().also { if (verdict == Verdict.GO_THEN_CANCEL) onCancel() }
            }
        }
    }

    /** [daos], their writing methods counted. */
    fun watch(daos: LocusDaos): LocusDaos = CountedDaos(daos, this)

    private suspend fun never(): Nothing = suspendCoroutineUninterceptedOrReturn { COROUTINE_SUSPENDED }

    internal companion object {
        const val DISK_FULL = "database or disk is full (this test's)"
    }
}
