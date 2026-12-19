package dev.locus.core.designsystem

import androidx.compose.material3.SnackbarHostState
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals

/** `onDismiss` runs once when a message goes without its action being performed, and not when its host is cancelled. */
class FeedbackDismissTest {
    private class Calls(var action: Int = 0, var dismiss: Int = 0)

    private fun TestScope.feedback(job: Job? = null): Pair<LocusFeedbackState, SnackbarHostState> {
        val host = SnackbarHostState()
        val scope = if (job == null) backgroundScope else kotlinx.coroutines.CoroutineScope(StandardTestDispatcher(testScheduler) + job)
        return LocusFeedbackState(host, scope) to host
    }

    private fun LocusFeedback.showUndo(calls: Calls) =
        show("3 chats deleted", action = "Undo", onAction = { calls.action++ }, onDismiss = { calls.dismiss++ })

    @Test
    fun `a message that goes away calls onDismiss once and not its action`() = runTest {
        val (state, host) = feedback()
        val calls = Calls()
        state.showUndo(calls)
        runCurrent()
        host.currentSnackbarData!!.dismiss()
        runCurrent()
        assertEquals(0, calls.action)
        assertEquals(1, calls.dismiss)
    }

    @Test
    fun `performing the action calls onAction and never onDismiss`() = runTest {
        val (state, host) = feedback()
        val calls = Calls()
        state.showUndo(calls)
        runCurrent()
        host.currentSnackbarData!!.performAction()
        runCurrent()
        assertEquals(1, calls.action)
        assertEquals(0, calls.dismiss)
    }

    @Test
    fun `a host that is cancelled while the message shows calls neither onDismiss nor the action`() = runTest {
        // Rotation recreates the activity and cancels its host: the owner's own undo window decides, not this.
        val job = Job()
        val (state, host) = feedback(job)
        val calls = Calls()
        state.showUndo(calls)
        runCurrent()
        job.cancel()
        runCurrent()
        host.currentSnackbarData?.dismiss()
        runCurrent()
        assertEquals(0, calls.dismiss)
        assertEquals(0, calls.action)
    }

    @Test
    fun `a queued message waits for the one showing, then calls onDismiss in turn`() = runTest {
        val (state, host) = feedback()
        val first = Calls()
        val second = Calls()
        state.showUndo(first)
        state.showUndo(second)
        runCurrent()
        host.currentSnackbarData!!.dismiss()
        runCurrent()
        assertEquals(1, first.dismiss)
        assertEquals(0, second.dismiss)
        host.currentSnackbarData!!.dismiss()
        runCurrent()
        assertEquals(1, second.dismiss)
    }
}
