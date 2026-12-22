package dev.locus.core.agent

import dev.locus.core.llm.LlmException
import dev.locus.core.llm.RetiredModelErrors
import dev.locus.core.model.ApiFormat
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A run that failed because its maker switched the model off (#781): the banner offers another model at once. */
class RetiredModelFailureTest {
    private val gone = LlmException(
        "Anthropic returned HTTP 404: model: claude-sonnet-4-5",
        httpStatus = 404,
        rawBody = """{"type":"error","error":{"type":"not_found_error","message":"model: claude-sonnet-4-5"}}""",
        errorCode = "not_found_error",
    )

    private fun failure(error: LlmException) =
        RunFailure.of(error, error.message.orEmpty(), "Anthropic", "claude-sonnet-4-5", 1_000, previous = null, transcriptMark = "m1", rawBody = error.rawBody)

    @Test
    fun `a retired model's failure offers Switch model the first time`() {
        val explained = assertNotNull(
            RetiredModelErrors.explain(gone, ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-sonnet-4-5", Instant.parse("2026-12-22T00:00:00Z")),
        )
        val f = failure(explained)
        assertTrue(f.modelRetired)
        assertTrue(f.suggestSwitchModel)
        assertEquals("Anthropic switched off Claude Sonnet 4.5 on 30 November 2026. Its replacement is Claude Sonnet 5.6.", explained.message)
        // The same 404 before the day is the provider's own error, offered nothing extra the first time.
        val before = failure(gone)
        assertFalse(before.modelRetired)
        assertFalse(before.suggestSwitchModel)
    }
}
