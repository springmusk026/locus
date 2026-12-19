package dev.locus.core.data.linux

import dev.locus.core.data.network.NetworkMetering
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The question before Linux downloads packages again on a metered connection. */
class MeteredGateTest {
    private val ask = MeteredDownload(MeteredDownload.Kind.Packages, 3)

    @Test
    fun `unmetered goes ahead without asking`() {
        val gate = MeteredGate(NetworkMetering.Unmetered)
        var ran = 0
        gate.run(ask) { ran++ }
        assertEquals(1, ran)
        assertNull(gate.asking.value)
    }

    @Test
    fun `metered asks, and Continue goes ahead once`() {
        val gate = MeteredGate { true }
        var ran = 0
        gate.run(ask) { ran++ }
        assertEquals(0, ran)
        assertEquals(ask, gate.asking.value)
        gate.accept()
        gate.accept()
        assertEquals(1, ran)
        assertNull(gate.asking.value)
    }

    @Test
    fun `Not now downloads nothing`() {
        val gate = MeteredGate { true }
        var ran = 0
        gate.run(ask) { ran++ }
        gate.dismiss()
        gate.accept()
        assertEquals(0, ran)
        assertNull(gate.asking.value)
    }
}
