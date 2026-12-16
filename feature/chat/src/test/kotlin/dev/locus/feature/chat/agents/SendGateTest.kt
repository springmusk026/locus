package dev.locus.feature.chat.agents

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Sends go one at a time: a second Send while the first is still uploading its files is refused, not reordered or lost. */
class SendGateTest {
    @Test
    fun `a second send while the first uploads is refused at once, and taken after`() = runTest {
        val gate = SendGate(backgroundScope)
        val upload = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        assertTrue(gate.offer { upload.await(); sent += "first" })
        // Busy from the moment it's taken, before any upload has finished.
        assertTrue(gate.busy)
        assertFalse(gate.offer { sent += "second" }, "refused, so its text goes back in the box")
        upload.complete(Unit)
        testScheduler.runCurrent()
        assertFalse(gate.busy)
        assertTrue(gate.offer { sent += "third" })
        testScheduler.runCurrent()
        assertEquals(listOf("first", "third"), sent)
    }

    @Test
    fun `a send that fails frees the gate`() = runTest {
        val gate = SendGate(backgroundScope)
        assertTrue(gate.offer { error("upload refused") })
        testScheduler.runCurrent()
        assertFalse(gate.busy)
    }
}
