package dev.locus.feature.chat

import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.RunFailure
import dev.locus.core.designsystem.RetirementLabel
import dev.locus.core.designsystem.retirementLabelText
import dev.locus.core.designsystem.retirementNoticeText
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.RetiredModelErrors
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelRetirements
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** How a retired model's failure, its row label and its banner read (#781), in English and in another language. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RetiredModelTextTest {
    private fun resources(locale: Locale): Resources {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        return context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(locale) }).resources
    }

    private val british = resources(Locale.UK)
    private val spanish = resources(Locale.forLanguageTag("es"))
    private val openAi = "https://api.openai.com/v1"

    private val gone = LlmException(
        "OpenAI returned HTTP 404: The model `gpt-4o` does not exist.",
        httpStatus = 404,
        rawBody = """{"error":{"message":"The model `gpt-4o` does not exist.","code":"model_not_found"}}""",
        errorCode = "model_not_found",
    )

    private fun failureAt(at: String, model: String = "gpt-4o", baseUrl: String = openAi, format: ApiFormat = ApiFormat.OPENAI_RESPONSES): Pair<String, RunFailure> {
        val e = RetiredModelErrors.explain(gone, format, baseUrl, model, Instant.parse(at)) ?: gone
        return e.message.orEmpty() to RunFailure.of(e, e.message.orEmpty(), "OpenAI", model, 0, null, "m1", e.rawBody)
    }

    @Test
    fun `after the day the chat's failure says the model was switched off and names the replacement`() {
        val (message, failure) = failureAt("2027-01-14T00:00:00Z")
        val shown = runErrorInWords(british, message, failure)
        assertEquals("OpenAI switched off GPT-4o on 14 January 2027. Its replacement is GPT-6 Luna.", shown)
        assertEquals(message, shown)
        val inSpanish = runErrorInWords(spanish, message, failure)
        assertNotEquals(shown, inSpanish)
        assertTrue("GPT-6 Luna" in inSpanish && "2027" in inSpanish, inSpanish)
        assertTrue(failure.suggestSwitchModel)
    }

    @Test
    fun `before the day, or for another error, the provider's error stays`() {
        val (message, failure) = failureAt("2027-01-13T23:59:59Z")
        assertEquals(gone.message, message)
        assertTrue("switched off" !in runErrorInWords(british, message, failure))
        val (onAzure, _) = failureAt("2027-02-01T00:00:00Z", baseUrl = "https://x.openai.azure.com/openai/v1")
        assertEquals(gone.message, onAzure)
        assertSame(null, RetiredModelErrors.explain(LlmException("rate limited", httpStatus = 429), ApiFormat.OPENAI_RESPONSES, openAi, "gpt-4o", Instant.parse("2027-02-01T00:00:00Z")))
    }

    @Test
    fun `a planned retirement says the maker planned it`() {
        val kimi = LlmException("Not found the model kimi-k2.6 or Permission denied", httpStatus = 404, rawBody = """{"error":{"message":"Not found the model kimi-k2.6 or Permission denied"}}""")
        val e = assertNotNull(RetiredModelErrors.explain(kimi, ApiFormat.OPENAI_CHAT, "https://api.moonshot.ai/v1", "kimi-k2.6", Instant.parse("2027-01-01T00:00:00Z")))
        val failure = RunFailure.of(e, e.message.orEmpty(), "Kimi", "kimi-k2.6", 0, null, "m1", e.rawBody)
        val shown = runErrorInWords(british, e.message.orEmpty(), failure)
        assertTrue(shown.startsWith("Moonshot AI planned to switch off Kimi K2.6 by the end of December 2026"), shown)
        assertTrue("switched off Kimi" !in shown)
    }

    @Test
    fun `row labels and banner sentences, on both sides of the day`() {
        val before = ModelRetirements.status(ApiFormat.OPENAI_RESPONSES, openAi, "gpt-4o", Instant.parse("2027-01-13T23:59:59Z"))!!
        val after = ModelRetirements.status(ApiFormat.OPENAI_RESPONSES, openAi, "gpt-4o", Instant.parse("2027-01-14T00:00:00Z"))!!
        assertEquals("Retiring 14 Jan 2027", retirementLabelText(british, RetirementLabel.of(before)!!))
        assertEquals("Switched off", retirementLabelText(british, RetirementLabel.of(after)!!))
        assertEquals("Being retired", retirementLabelText(british, RetirementLabel.of(null, deprecated = true)!!))
        assertEquals(null, RetirementLabel.of(null, deprecated = false))
        assertEquals(RetirementLabel.Retiring(LocalDate.parse("2027-01-14")), RetirementLabel.of(before))
        assertEquals(
            "OpenAI retires GPT-4o on 14 January 2027. Its replacement is GPT-6 Luna.",
            retirementNoticeText(british, before, "GPT-4o", "GPT-6 Luna"),
        )
        assertEquals(
            "OpenAI switched off GPT-4o on 14 January 2027, so requests to it fail. Its replacement is GPT-6 Luna.",
            retirementNoticeText(british, after, "GPT-4o", "GPT-6 Luna"),
        )
        val kimiBefore = ModelRetirements.status(ApiFormat.OPENAI_CHAT, "https://api.moonshot.ai/v1", "kimi-k2.6", Instant.parse("2026-12-31T23:59:59Z"))!!
        val kimiAfter = ModelRetirements.status(ApiFormat.OPENAI_CHAT, "https://api.moonshot.ai/v1", "kimi-k2.6", Instant.parse("2027-01-01T00:00:00Z"))!!
        assertEquals("Moonshot AI plans to retire Kimi K2.6 by the end of December 2026. Its replacement is Kimi K3.1 Pro.", retirementNoticeText(british, kimiBefore, "Kimi K2.6", "Kimi K3.1 Pro"))
        val past = retirementNoticeText(british, kimiAfter, "Kimi K2.6", "Kimi K3.1 Pro")
        assertTrue(past.startsWith("Moonshot AI planned to retire Kimi K2.6 by the end of December 2026, so it may no longer answer."), past)
        assertEquals("May be switched off", retirementLabelText(british, RetirementLabel.of(kimiAfter)!!))
        assertNotEquals(retirementNoticeText(british, before, "GPT-4o", "GPT-6 Luna"), retirementNoticeText(spanish, before, "GPT-4o", "GPT-6 Luna"))
    }
}
