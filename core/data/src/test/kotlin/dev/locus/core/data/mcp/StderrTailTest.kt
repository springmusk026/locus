package dev.locus.core.data.mcp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.ByteArrayInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** A server's stderr tail starts at a whole line, so a secret cut in half at the front can't slip past the scrub. */
class StderrTailTest {
    @Test
    fun `the kept end starts at a whole line`() = runBlocking {
        val secret = "abcdef0123456789"
        val text = "first line with $secret here\nsecond\nthird line\n"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // Room for the last two lines and part of the first, whose secret the cut would split.
        val tail = StderrTail(ByteArrayInputStream(text.toByteArray()), scope, max = 30) { it.replace(secret, "[secret]") }
        tail.drain()
        val kept = tail.text()
        assertEquals("second\nthird line", kept)
        assertFalse("0123456789" in kept)
        scope.cancel()
    }
}
