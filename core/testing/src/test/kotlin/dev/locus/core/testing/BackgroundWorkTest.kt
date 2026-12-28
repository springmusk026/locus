package dev.locus.core.testing

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertTrue

class BackgroundWorkTest {
    @get:Rule val main = MainDispatcherRule()

    @Test
    fun `background work on a real thread has ended, back on Main, before the test does`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        var ended = false
        val work = backgroundScope.launch {
            withContext(Dispatchers.Main.immediate) {
                withContext(Dispatchers.IO) {
                    entered.complete(Unit)
                    ended = release.await(10, TimeUnit.SECONDS)
                }
            }
        }
        entered.await()
        // Let go only once the scope is being ended: cancelling alone doesn't stop a thread that's busy.
        thread { while (!work.isCancelled) Thread.onSpinWait(); release.countDown() }

        endBackgroundWork()

        assertTrue(ended && work.isCompleted)
    }
}
