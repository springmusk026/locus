package dev.locus.core.agent

import kotlin.test.Test
import kotlin.test.assertEquals

/** A scrubber with its own wording: a chat export's `[redacted]` (#683). */
class SecretScrubberWordingTest {
    @Test
    fun `an export's scrubber says redacted, and leaves what's already scrubbed`() {
        val export = SecretScrubber(listOf("vault-value-xyz"), vaultLabel = "[redacted]", patternLabel = "[redacted]")
        assertEquals("DB_PASSWORD=[redacted] and [redacted]", export.scrub("DB_PASSWORD=hunter2hunter2 and vault-value-xyz"))
        assertEquals("password=[secret] token: [redacted]", export.scrub("password=[secret] token: [redacted]"))
    }
}
