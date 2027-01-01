package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A request to a retired model says so in plain words, only after its day and only for a missing model (#781). */
class RetiredModelErrorsTest {
    private val openAiGone = LlmException(
        "OpenAI returned HTTP 404: The model `gpt-5` does not exist or you do not have access to it.",
        httpStatus = 404,
        rawBody = """{"error":{"message":"The model `gpt-5` does not exist or you do not have access to it.","type":"invalid_request_error","code":"model_not_found"}}""",
        errorCode = "model_not_found",
        requestId = "req_1",
    )
    private val anthropicGone = LlmException(
        "Anthropic returned HTTP 404: model: claude-opus-4-5",
        httpStatus = 404,
        rawBody = """{"type":"error","error":{"type":"not_found_error","message":"model: claude-opus-4-5"}}""",
        errorCode = "not_found_error",
    )
    private val kimiGone = LlmException(
        "Moonshot returned HTTP 404: Not found the model kimi-k2.6 or Permission denied",
        httpStatus = 404,
        rawBody = """{"error":{"message":"Not found the model kimi-k2.6 or Permission denied","type":"resource_not_found_error"}}""",
    )

    private class Failing(private val error: Throwable, override val format: ApiFormat) : ChatModel {
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow { throw error }
    }

    private suspend fun failure(error: Throwable, format: ApiFormat, baseUrl: String, model: String, now: String): Throwable {
        val wrapped = RetirementAwareChatModel(Failing(error, format), baseUrl, model) { Instant.parse(now).toEpochMilli() }
        return assertFailsWith<Throwable> { wrapped.stream(ChatRequest("", emptyList(), emptyList())).toList() }
    }

    @Test
    fun `after a firm day a missing model is said to be switched off, with its replacement`() = runTest {
        val e = failure(openAiGone, ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5", "2026-12-11T00:00:00Z") as LlmException
        assertEquals("OpenAI switched off GPT-5 on 11 December 2026. Its replacement is GPT-6.2 Sol.", e.message)
        assertEquals(LlmErrorText.Kind.MODEL_SWITCHED_OFF, e.text?.kind)
        assertEquals("2026-12-11", e.text?.day)
        // Everything else is the provider's: Details, retries and fallbacks read it as before.
        assertEquals(404, e.httpStatus)
        assertEquals("model_not_found", e.errorCode)
        assertEquals("req_1", e.requestId)
        assertEquals(openAiGone.rawBody, e.rawBody)
        assertEquals(openAiGone.kind, e.kind)
        assertSame(e, e.llmFailure())

        val opus = failure(anthropicGone, ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-4-5", "2027-01-22T00:00:00Z")
        assertEquals("Anthropic switched off Claude Opus 4.5 on 22 January 2027. Its replacement is Claude Opus 5.6.", opus.message)
    }

    @Test
    fun `before the day the provider's error stays`() = runTest {
        assertSame(anthropicGone, failure(anthropicGone, ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-4-5", "2027-01-21T23:59:59Z"))
        assertSame(openAiGone, failure(openAiGone, ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-4o", "2027-01-13T23:59:59Z"))
    }

    @Test
    fun `any other error, model or host stays as it was`() = runTest {
        val after = "2027-06-01T00:00:00Z"
        val rateLimited = LlmException("OpenAI is limiting how often requests can be made (HTTP 429).", httpStatus = 429, retryable = true, kind = LlmFailure.RATE_LIMIT)
        assertSame(rateLimited, failure(rateLimited, ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5", after))
        val badKey = LlmException("OpenAI didn't accept the API key (HTTP 401).", httpStatus = 401, kind = LlmFailure.AUTH)
        assertSame(badKey, failure(badKey, ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5", after))
        val wrongUrl = LlmException("Not Found", httpStatus = 404, rawBody = "<html>Not Found</html>")
        assertSame(wrongUrl, failure(wrongUrl, ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5", after))
        val offline = java.io.IOException("Unable to resolve host")
        assertSame(offline, failure(offline, ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5", after))
        // A model that isn't retired, and the same model on Azure or OpenRouter.
        assertSame(openAiGone, failure(openAiGone, ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5.2", after))
        assertSame(openAiGone, failure(openAiGone, ApiFormat.OPENAI_RESPONSES, "https://my.openai.azure.com/openai/v1", "gpt-5", after))
        assertSame(openAiGone, failure(openAiGone, ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "gpt-5", after))
        assertSame(openAiGone, failure(openAiGone, ApiFormat.CHATGPT, "https://chatgpt.com/backend-api/codex", "gpt-5", after))
    }

    @Test
    fun `a planned retirement says the maker planned it, and only from January`() = runTest {
        val base = "https://api.moonshot.ai/v1"
        assertSame(kimiGone, failure(kimiGone, ApiFormat.OPENAI_CHAT, base, "kimi-k2.6", "2026-12-31T23:59:59Z"))
        val e = failure(kimiGone, ApiFormat.OPENAI_CHAT, base, "kimi-k2.6", "2027-01-01T00:00:00Z") as LlmException
        assertEquals(LlmErrorText.Kind.MODEL_PLANNED_OFF, e.text?.kind)
        assertEquals(
            "Moonshot AI planned to switch off Kimi K2.6 by the end of December 2026, and it now says the model can't be found. Its replacement is Kimi K3.1 Pro.",
            e.message,
        )
        assertTrue("switched off Kimi" !in e.message.orEmpty())
    }

    @Test
    fun `a planned day without a replacement says so, and to choose another model`() = runTest {
        val base = "https://dashscope-intl.aliyuncs.com/compatible-mode/v1"
        assertSame(openAiGone, failure(openAiGone, ApiFormat.OPENAI_CHAT, base, "qwen3.5-plus", "2027-01-18T23:59:59Z"))
        val e = failure(openAiGone, ApiFormat.OPENAI_CHAT, base, "qwen3.5-plus", "2027-01-19T00:00:00Z") as LlmException
        assertEquals(LlmErrorText.Kind.MODEL_PLANNED_OFF_DAY, e.text?.kind)
        assertEquals("Alibaba Cloud planned to switch off Qwen3.5 Plus on 19 January 2027, and it now says the model can't be found. Choose another model.", e.message)
    }

    @Test
    fun `the wording without a day still names the replacement`() {
        assertEquals("OpenAI switched off GPT-5. Its replacement is GPT-6.2 Sol.", LlmErrorText(LlmErrorText.Kind.MODEL_SWITCHED_OFF, listOf("OpenAI", "GPT-5", "GPT-6.2 Sol")).english)
        assertNull(RetiredModelErrors.explain(IllegalStateException("x"), ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5", Instant.parse("2027-01-01T00:00:00Z")))
    }

    /** What a scheduled task keeps of a failure is its text: a model that is gone is told from it (#668). */
    @Test
    fun `a stored failure says when the model is gone`() {
        for (gone in listOf(
            "Failed: OpenAI switched off GPT-4o on 14 January 2027. Its replacement is GPT-6 Luna.",
            "Failed: Moonshot AI planned to switch off Kimi K2.6 by the end of December 2026, and it now says the model can't be found. Its replacement is Kimi K3.1 Pro.",
            "Failed: OpenRouter returned HTTP 404: The model `x/y` does not exist",
            "Failed: Anthropic returned HTTP 404: model: claude-old",
            "Failed: Ollama returned HTTP 404: model \"llama9\" not found, try pulling it first",
        )) assertTrue(ConnectionErrors.saysModelGone(gone), gone)
        for (other in listOf(
            "Failed: OpenAI returned HTTP 404: Not Found", "Failed: No network.", "Failed: OpenAI returned HTTP 500: The model `m` does not exist",
            "Failed: The light was switched off.", "",
        )) assertFalse(ConnectionErrors.saysModelGone(other), other)
    }
}
