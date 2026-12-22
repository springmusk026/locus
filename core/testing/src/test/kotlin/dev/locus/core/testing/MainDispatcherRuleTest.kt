package dev.locus.core.testing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.runner.Description
import org.junit.runners.model.Statement
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * #800: a view model's work that ends on a real thread resumes on Main, and doing that while the rule
 * resets Main fails a test at random. The rule clears the view models a test owns and waits for them first.
 */
class MainDispatcherRuleTest {

    private val description = Description.createTestDescription(MainDispatcherRuleTest::class.java, "body")

    private fun MainDispatcherRule.run(body: () -> Unit) = apply(
        object : Statement() {
            override fun evaluate() = body()
        },
        description,
    ).evaluate()

    private class HopsToIo : ViewModel() {
        init {
            viewModelScope.launch { withContext(Dispatchers.IO) {} }
        }
    }

    /**
     * Before the fix (view model not cleared, Main reset at once) this failed with the ISE within a few
     * hundred iterations (74 and 352 in two runs). The scope check fails on the first one if the rule
     * stops clearing or waiting.
     */
    @Test
    fun `an owned view model's IO work never resumes on Main while it is reset`() {
        repeat(ITERATIONS) { i ->
            val rule = MainDispatcherRule()
            lateinit var scope: Job
            try {
                rule.run { scope = rule.own(HopsToIo()).viewModelScope.coroutineContext.job }
            } catch (e: Throwable) {
                throw AssertionError("failed at iteration ${i + 1}", e)
            }
            assertTrue(scope.isCancelled && scope.isCompleted, "iteration ${i + 1}: the scope was still $scope")
        }
    }

    /** Its work blocks a real thread until it is cleared, and records when it ends. */
    private class Blocked(events: MutableList<String>) : ViewModel() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        init {
            viewModelScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        started.countDown()
                        release.await()
                        events += "work done"
                    }
                } finally {
                    events += "view model coroutine ended"
                }
            }
        }

        override fun onCleared() = release.countDown()
    }

    private fun waitsForWorkOnARealThread(dispatcher: TestDispatcher) {
        val events = CopyOnWriteArrayList<String>()
        val rule = MainDispatcherRule(dispatcher)
        var vm: Blocked? = null
        try {
            rule.run {
                val owned = rule.own(Blocked(events))
                vm = owned
                dispatcher.scheduler.runCurrent()
                assertTrue(owned.started.await(WAIT_SECONDS, TimeUnit.SECONDS))
                events += "body ended"
            }
            events += "rule finished"
        } finally {
            vm?.release?.countDown()
        }
        assertEquals(listOf("body ended", "work done", "view model coroutine ended", "rule finished"), events)
    }

    @Test
    fun `Main is reset only after an unconfined view model's work on a real thread ends`() =
        waitsForWorkOnARealThread(UnconfinedTestDispatcher())

    @Test
    fun `Main is reset only after a standard view model's work on a real thread ends`() =
        waitsForWorkOnARealThread(StandardTestDispatcher())

    private class Stuck(gate: CompletableDeferred<Unit>) : ViewModel() {
        init {
            viewModelScope.launch { withContext(NonCancellable) { gate.await() } }
        }
    }

    @Test
    fun `a view model that never finishes fails the test by name and Main is still reset`() {
        val gate = CompletableDeferred<Unit>()
        val rule = MainDispatcherRule(clearTimeout = 200.milliseconds)
        lateinit var scope: Job
        val error = assertFailsWith<AssertionError> {
            rule.run { scope = rule.own(Stuck(gate)).viewModelScope.coroutineContext.job }
        }
        assertTrue(error.message.orEmpty().contains(Stuck::class.qualifiedName!!), error.message)
        assertFalse(mainIsSet(), "Main was left set to the rule's dispatcher")
        // Let the stuck coroutine end on a Main of its own.
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            gate.complete(Unit)
            assertTrue(scope.isCompleted)
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** Whether Main is an unconfined test dispatcher; the platform's isn't one, or doesn't exist in a plain JVM test. */
    private fun mainIsSet() = runCatching { !Dispatchers.Main.isDispatchNeeded(EmptyCoroutineContext) }.getOrDefault(false)

    private class FailsWhileWorking(events: MutableList<String>) : ViewModel() {
        val work = Blocked(events)

        init {
            viewModelScope.launch { error("nobody catches this") }
        }
    }

    @Test
    fun `a view model is still cleared when its test left an exception nobody caught`() {
        // From the first runTest in a JVM on, such exceptions are kept for the next one, which then refuses to start.
        runTest {}
        val events = CopyOnWriteArrayList<String>()
        val rule = MainDispatcherRule()
        lateinit var work: Job
        val error = assertFailsWith<IllegalStateException> {
            rule.run {
                val vm = rule.own(FailsWhileWorking(events))
                work = rule.own(vm.work).viewModelScope.coroutineContext.job
                assertTrue(vm.work.started.await(WAIT_SECONDS, TimeUnit.SECONDS))
            }
        }
        assertTrue(error.suppressedExceptions.any { it.message == "nobody catches this" }, error.stackTraceToString())
        assertTrue(work.isCompleted, "the view model's work was still $work")
        assertEquals(listOf("work done", "view model coroutine ended"), events)
        assertFalse(mainIsSet())
    }

    @Test
    fun `owning a view model twice clears it once`() {
        var cleared = 0
        val vm = object : ViewModel() {
            override fun onCleared() {
                cleared++
            }
        }
        val rule = MainDispatcherRule()
        rule.run {
            rule.own(vm)
            rule.own(vm)
        }
        assertEquals(1, cleared)
    }

    private companion object {
        const val ITERATIONS = 3_000
        const val WAIT_SECONDS = 10L
    }
}
