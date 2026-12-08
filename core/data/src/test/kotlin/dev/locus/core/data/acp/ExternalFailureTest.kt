package dev.locus.core.data.acp

import org.junit.Test
import kotlin.test.assertEquals

/** What an agent's error shows: its words and links, without support-only ids. */
class ExternalFailureTest {
    @Test
    fun `request ids are taken out, the support link stays`() {
        val raw = "Contact support: https://support.aws.amazon.com/#/contacts/kiro (Request ID: 00000000-0000-4000-8000-000000000000)"
        val words = ExternalFailure.readable(raw)
        assertEquals("Contact support: https://support.aws.amazon.com/#/contacts/kiro", words)
        assertEquals("https://support.aws.amazon.com/#/contacts/kiro", ExternalFailure(words, "hi").link)
    }

    @Test
    fun `bare uuids and trace ids go`() {
        assertEquals("Rate limited. Try later.", ExternalFailure.readable("Rate limited. Try later. 123e4567-e89b-12d3-a456-426614174000"))
        assertEquals("Quota reached.", ExternalFailure.readable("Quota reached. trace_id=abc123"))
    }

    @Test
    fun `plain messages are untouched`() {
        assertEquals("Model not available on your plan.", ExternalFailure.readable("Model not available on your plan."))
    }
}
