package dev.locus.core.data.repository

import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A model list that can't reach its provider says so in plain words, not the exception's text (docs/design/ui-audit-2026-12.md). */
class ModelListFailureTest {
    @Test
    fun noConnectionIsUnreachable() {
        assertTrue(isUnreachable(UnknownHostException("Unable to resolve host \"openrouter.ai\"")))
        assertTrue(isUnreachable(ConnectException("Failed to connect")))
        assertTrue(isUnreachable(SocketTimeoutException("timeout")))
    }

    @Test
    fun aWrappedConnectionFailureIsUnreachable() {
        assertTrue(isUnreachable(IOException("request failed", UnknownHostException("openrouter.ai"))))
    }

    @Test
    fun anAnswerWithAnErrorIsNot() {
        assertFalse(isUnreachable(IOException("401: invalid key")))
        assertFalse(isUnreachable(IllegalStateException("bad JSON")))
    }
}
