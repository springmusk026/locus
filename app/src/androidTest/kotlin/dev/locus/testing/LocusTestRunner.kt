package dev.locus.testing

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.util.Log
import androidx.test.runner.AndroidJUnitRunner
import dagger.hilt.android.testing.CustomTestApplication
import dev.locus.LocusStartup
import java.util.concurrent.atomic.AtomicInteger

/**
 * The instrumentation runner (app/build.gradle.kts): runs every test in [LocusTestApplication_Application],
 * Hilt's test application built on [LocusTestApplicationBase].
 * https://developer.android.com/training/dependency-injection/hilt-testing#instrumented-tests
 */
class LocusTestRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader?, className: String?, context: Context?): Application =
        super.newApplication(cl, LocusTestApplication_Application::class.java.name, context)

    /**
     * A broadcast to one of Locus's Hilt receivers (ReminderReceiver gets BOOT_COMPLETED, for one) can reach
     * a test process before a test has built the graph: while the orchestrator lists the tests, or before
     * HiltAndroidRule runs. In the app the graph is always there; Hilt's test application throws instead,
     * and that crash made the whole suite pass with 0 tests (#862). Such a broadcast is dropped: no test
     * waits for it yet. Every other exception, a receiver's own included, still ends the run.
     */
    override fun onException(obj: Any?, e: Throwable): Boolean {
        if (obj !is BroadcastReceiver || !e.isMissingTestGraph()) return super.onException(obj, e)
        Log.w("LocusTestRunner", "Dropped a broadcast to ${obj.javaClass.name}: no test has built the Hilt graph yet")
        // ActivityThread.handleReceiver has already told the system this broadcast is over, and once the
        // exception is handled it would do so again ("Broadcast already finished") unless the receiver has
        // given up its pending result, which is what goAsync does.
        obj.goAsync()
        droppedBroadcasts.incrementAndGet()
        return true
    }

    /** Hilt's "The component was not created", by where it's thrown rather than by its words. */
    private fun Throwable.isMissingTestGraph(): Boolean = this is IllegalStateException &&
        stackTrace.take(GRAPH_FRAMES).any { it.className == TEST_COMPONENT_MANAGER && it.methodName == "generatedComponent" }

    companion object {
        /** Broadcasts this process dropped because no graph existed yet. */
        val droppedBroadcasts = AtomicInteger()

        private const val TEST_COMPONENT_MANAGER = "dagger.hilt.android.internal.testing.TestApplicationComponentManager"

        /** Preconditions.checkState, then generatedComponent itself. */
        private const val GRAPH_FRAMES = 2
    }
}

/**
 * What Hilt's test application extends. Unlike plain HiltTestApplication it starts the way
 * LocusApplication does: a confirmed restore is applied in attachBaseContext, before anything opens
 * Locus's files, so RestoreTest exercises the real startup path.
 *
 * Per Hilt's rules (https://dagger.dev/hilt/testing#custom-test-application) it has no @Inject fields
 * and doesn't touch the graph, which exists only once a test's HiltAndroidRule runs. The rest of
 * startup ([LocusStartup.afterInjection]) runs from [LocusTestRule] after injection instead. Not
 * done here: making the process non-dumpable and installing the crash recorder, which would get in
 * the way of the test tools.
 */
open class LocusTestApplicationBase : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        rescheduleTasks = LocusStartup.beforeProviders(base)
    }

    companion object {
        /** Whether this process's start owes a reschedule of scheduled tasks (a restore ran). */
        @Volatile var rescheduleTasks: Boolean = false
            private set
    }
}

@CustomTestApplication(LocusTestApplicationBase::class)
interface LocusTestApplication
