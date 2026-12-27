package dev.locus.core.testing

import dev.locus.core.model.AppSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext

/** What outlives a process: the folder [root] with every file (the database's too), and the DataStores' content. */
class TestDisk(val root: File, val settings: AppSettings)

/**
 * One process of the app, for a test that starts it again: a [TestGraph] over [disk] whose database is the real one in
 * a file ([RoomFile]), or [inMemory] where the desktop SQLite isn't on the classpath. The application scope is as in the
 * app: a failed coroutine doesn't end the others ([escaped] keeps the errors).
 *
 * When [steps] kill it, or [end] does, its disk is copied at that moment ([left]) and none of its coroutines runs again,
 * not even a `finally`: what Android does to a process. The next process starts on the copy.
 *
 * With a [clock], the times that order chats and results are the test's ([StampedDaos]) rather than the machine's.
 */
class TestProcess(
    disk: TestDisk,
    scheduler: TestCoroutineScheduler,
    val steps: Steps = Steps(),
    private val inMemory: FakeDatabase? = null,
    clock: (() -> Long)? = null,
) : AutoCloseable {
    /** Exceptions the application scope caught, which the app writes to Diagnostics. */
    val escaped: MutableList<Throwable> = CopyOnWriteArrayList()

    private val dispatcher = ProcessDispatcher(StandardTestDispatcher(scheduler), steps)
    val scope = CoroutineScope(SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, e -> escaped += e })
    private val context = TestContext(disk.root)
    private val room = if (inMemory == null) RoomFile(context, File(disk.root, DATABASE), dispatcher, steps) else null

    /** The database without the counting, for a test's own reads. */
    val stored: LocusDaos = room?.daos ?: inMemory!!

    /** What the graph runs on, for the classes a test adds to it: [stored], with the test's times when there is a clock. */
    val daos: LocusDaos = clock?.let { StampedDaos(stored, it) } ?: stored

    val graph = TestGraph(scope, disk.settings, disk.root, dispatcher, database = inMemory ?: FakeDatabase(), steps = steps, storage = daos)

    /** Database writes that went round [Steps]; anything here means a step was missed. */
    val problems: List<String> get() = room?.problems.orEmpty()

    private var left: TestDisk? = null

    init {
        steps.onKill = {
            val copy = Files.createTempDirectory("locus-process").toFile()
            disk.root.copyRecursively(copy, overwrite = true)
            left = TestDisk(copy, graph.settingsStore.value)
        }
    }

    /** Ends the process now if it isn't dead yet, and returns the disk as it left it. */
    fun end(): TestDisk {
        steps.kill()
        return checkNotNull(left)
    }

    /** Closes the database's files. The process must have ended. */
    override fun close() {
        room?.close()
    }

    private companion object {
        const val DATABASE = "databases/locus.db"
    }
}

/** [real] while the process of [steps] lives; what is dispatched or due after that is dropped. */
@OptIn(InternalCoroutinesApi::class)
private class ProcessDispatcher(private val real: TestDispatcher, private val steps: Steps) : CoroutineDispatcher(), Delay by (real as Delay) {
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (steps.alive) real.dispatch(context) { if (steps.alive) block.run() }
    }
}
