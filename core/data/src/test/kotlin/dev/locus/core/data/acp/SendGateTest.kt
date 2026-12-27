package dev.locus.core.data.acp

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

    @Test
    fun `Locus is held from Send until the agent is done with a message with files, once each`() = runTest {
        val held = mutableListOf<Boolean>()
        val done = CompletableDeferred<Unit>()
        val gate = SendGate(backgroundScope, { held += it }) { done.await() }
        gate.offer { }
        testScheduler.runCurrent()
        assertEquals(emptyList(), held, "nothing to copy")
        val upload = CompletableDeferred<Unit>()
        gate.offer(files = true) { upload.await() }
        assertEquals(listOf(true), held)
        upload.complete(Unit)
        testScheduler.runCurrent()
        assertFalse(gate.busy)
        assertEquals(listOf(true), held, "the turn it started still runs")
        done.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(listOf(true, false), held)
    }

    @Test
    fun `a send made before the chat went on elsewhere is late, one made after isn't`() = runTest {
        val gate = SendGate(backgroundScope)
        val upload = CompletableDeferred<Unit>()
        val late = mutableListOf<Boolean>()
        gate.offer { upload.await(); late += gate.late }
        gate.offer { late += gate.late }
        testScheduler.runCurrent()
        gate.wentOn()
        gate.offer { late += gate.late }
        upload.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(listOf(true, true, false), late)
    }

    @Test
    fun `stopping the files gives the message back, ends that send only, and names no file any more`() = runTest {
        val held = mutableListOf<Boolean>()
        val gate = SendGate(backgroundScope, { held += it })
        val sent = mutableListOf<String>()
        val back = mutableListOf<String>()
        gate.stopFiles()
        gate.offer(files = true) {
            gate.files(giveBack = { back += "first" }) { onFile -> onFile("a.mp4"); kotlinx.coroutines.awaitCancellation() }
            sent += "first"
        }
        gate.offer { sent += "second" }
        testScheduler.runCurrent()
        assertEquals("a.mp4", gate.file.value)
        gate.stopFiles()
        assertEquals(listOf("first"), back)
        assertEquals(null, gate.file.value)
        gate.stopFiles()
        testScheduler.runCurrent()
        assertEquals(listOf("first"), back)
        assertEquals(listOf("second"), sent)
        assertEquals(listOf(true, false), held)
    }

    @Test
    fun `once the files are there the message goes, and can't be given back too`() = runTest {
        val gate = SendGate(backgroundScope)
        val sent = mutableListOf<String>()
        val rest = CompletableDeferred<Unit>()
        gate.offer(files = true) {
            sent += gate.files(giveBack = { sent += "back" }) { onFile -> onFile("a.mp4"); "with a.mp4" }
            rest.await()
            sent += "done"
        }
        testScheduler.runCurrent()
        assertEquals(null, gate.file.value)
        gate.stopFiles()
        rest.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(listOf("with a.mp4", "done"), sent)
    }

    @Test
    fun `stopped, nothing goes any more and nothing is held`() = runTest {
        val held = mutableListOf<Boolean>()
        val gate = SendGate(backgroundScope, { held += it })
        val upload = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        gate.offer(files = true) { upload.await(); sent += "first" }
        gate.offer { sent += "second" }
        testScheduler.runCurrent()
        gate.stop()
        upload.complete(Unit)
        gate.offer { sent += "third" }
        testScheduler.runCurrent()
        assertEquals(emptyList(), sent)
        assertFalse(gate.busy)
        assertEquals(listOf(true, false), held)
    }
}
