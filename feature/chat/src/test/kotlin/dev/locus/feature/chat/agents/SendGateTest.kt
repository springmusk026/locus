package dev.locus.feature.chat.agents

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Sends go in order: a second Send while the first is still uploading its files waits for it, never overtakes or vanishes. */
class SendGateTest {
    @Test
    fun `a second send while the first uploads is taken and goes after it`() = runTest {
        val gate = SendGate(backgroundScope)
        val upload = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        gate.offer { upload.await(); sent += "first" }
        // Busy from the moment it's taken, before any upload has finished.
        assertTrue(gate.busy)
        gate.offer { sent += "second" }
        testScheduler.runCurrent()
        assertEquals(emptyList(), sent, "the second waits for the first's files")
        upload.complete(Unit)
        testScheduler.runCurrent()
        assertFalse(gate.busy)
        gate.offer { sent += "third" }
        testScheduler.runCurrent()
        assertEquals(listOf("first", "second", "third"), sent)
    }

    @Test
    fun `a send that fails doesn't hold the next`() = runTest {
        val gate = SendGate(backgroundScope)
        val sent = mutableListOf<String>()
        gate.offer { error("upload refused") }
        gate.offer { sent += "next" }
        testScheduler.runCurrent()
        assertFalse(gate.busy)
        assertEquals(listOf("next"), sent)
    }
}
