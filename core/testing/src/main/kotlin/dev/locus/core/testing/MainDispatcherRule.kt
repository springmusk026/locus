package dev.locus.core.testing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Points Dispatchers.Main (and so viewModelScope) at a test dispatcher for each test. Unconfined by
 * default so launched work runs eagerly; virtual time is shared with runTest when it uses this
 * dispatcher's scheduler.
 *
 * A test hands every view model it makes to [own]. When the test ends the rule clears them and waits
 * until their scopes have finished before it resets Main: a view model's work still on a real thread
 * (a `withContext(io)`, a flowOn producer) resumes on Main when it ends, and doing that while Main is
 * being reset fails a test at random with "Dispatchers.Main is used concurrently with setting it"
 * (#800). [clearTimeout] bounds that wait.
 */
class MainDispatcherRule(
    val dispatcher: TestDispatcher = UnconfinedTestDispatcher(),
    private val clearTimeout: Duration = 20.seconds,
) : TestWatcher() {
    private val lock = Any()
    private var host = ViewModelHost()
    private val owned = mutableListOf<Pair<ViewModel, Job>>()

    /** Clears [vm] when the test ends, before Main is reset. Owning the same view model twice is harmless. */
    fun <T : ViewModel> own(vm: T): T = synchronized(lock) {
        if (owned.none { it.first === vm }) {
            host.add(vm)
            owned += vm to vm.viewModelScope.coroutineContext.job
        }
        vm
    }

    override fun starting(description: Description) = Dispatchers.setMain(dispatcher)

    override fun finished(description: Description) {
        try {
            clearOwned()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun clearOwned() {
        val (toClear, scopes) = synchronized(lock) {
            val taken = host to owned.toList()
            host = ViewModelHost()
            owned.clear()
            taken
        }
        if (scopes.isEmpty()) return
        // runTest runs this dispatcher's scheduler (a cancelled coroutine on a StandardTestDispatcher only
        // finishes once its continuation runs) and blocks until another thread dispatches to it, so the
        // wait needs no polling. Its timeout is wall-clock time.
        try {
            clear(toClear)
        } catch (e: AssertionError) {
            // runTest's timeout (UncompletedCoroutinesError, an AssertionError).
            val running = scopes.filterNot { it.second.isCompleted }
            if (running.isEmpty()) throw e
            throw AssertionError(
                "View models still running $clearTimeout after the test ended, so Main can't be reset safely: " +
                    running.joinToString { (vm, job) ->
                        "${vm::class.qualifiedName} (${job.children.filterNot(Job::isCompleted).toList()})"
                    },
                e,
            )
        }
    }

    /**
     * Clears [host]. runTest refuses to start while a coroutine exception nobody caught is waiting to be
     * reported (one from the test's body, say): that exception still fails the test, but only once the view
     * models are cleared, which its second start does.
     */
    private fun clear(host: ViewModelHost) {
        var started = false
        try {
            runTest(dispatcher, clearTimeout) {
                started = true
                host.clear()
            }
        } catch (e: IllegalStateException) {
            if (!started) runTest(dispatcher, clearTimeout) { host.clear() }
            throw e
        }
    }
}
