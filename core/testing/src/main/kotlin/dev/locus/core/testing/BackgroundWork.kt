package dev.locus.core.testing

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope

/**
 * Ends what the test left running in its backgroundScope and waits for it; the last thing a test does, after its
 * [ViewModelHost.clear]. runTest cancels that scope itself but doesn't wait: work of the app's scope that hops between
 * Main and a real thread (a coding agent's send, `withContext(Dispatchers.IO)` inside `withContext(Dispatchers.Main)`)
 * would come back to Main after [MainDispatcherRule] has reset it, and fail whichever test runs next.
 */
suspend fun TestScope.endBackgroundWork() = backgroundScope.coroutineContext.job.cancelAndJoin()
