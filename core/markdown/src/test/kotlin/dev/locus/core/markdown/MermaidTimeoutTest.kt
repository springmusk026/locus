package dev.locus.core.markdown

import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MermaidTimeoutTest {
    @Test
    fun aRendererThatNeverAnswersDoesNotHoldTheRendererForever() = runBlocking {
        // evaluateJavascript on a dead or wedged renderer: the callback never comes (#568).
        val answer = awaitCallback<String>(timeoutMs = 50) { _ -> }
        assertNull(answer)
    }

    @Test
    fun anAnswerComesThrough() = runBlocking {
        assertEquals("\"ok\"", awaitCallback<String>(timeoutMs = 1_000) { done -> done("\"ok\"") })
    }
}
