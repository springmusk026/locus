package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelNames
import dev.locus.core.model.ModelRetirements
import dev.locus.core.model.RetirementPlan
import dev.locus.core.model.RetirementStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import java.time.Instant

/**
 * A request to a model its maker has retired, said in plain words (docs/design/model-retirements.md): when the
 * provider answers that the model isn't there ([ConnectionErrors.modelNotFound]: Anthropic's 404 `not_found_error`,
 * OpenAI's `model_not_found` and the like) and [ModelRetirements] has the model past its day on that provider, the
 * failure says the maker switched it off on that day, or planned to on that day or by the end of that month, and names
 * the replacement if there is one. Before the day, or for any other error, the error stays as it was.
 *
 * The new failure keeps everything else (status, code, ids, body, kind), so retries, fallbacks and Details work as
 * before, and its [LlmException.text] lets screens word it in the user's language.
 */
object RetiredModelErrors {
    /** [error] reworded for [model] on a provider of [format] at [baseUrl] at [now], or null to keep it as it is. */
    fun explain(error: Throwable, format: ApiFormat, baseUrl: String, model: String, now: Instant): LlmException? {
        val failure = error.llmFailure()?.takeIf(::modelMissing)
        val retired = ModelRetirements.status(format, baseUrl, model, now)?.takeIf { it.after }
        return if (failure == null || retired == null) null else reworded(failure, textFor(model, retired), error)
    }

    private fun reworded(failure: LlmException, text: LlmErrorText, cause: Throwable) = LlmException(
        text.english, failure.httpStatus, retryable = false, cause = cause, kind = failure.kind, retryAfterMs = failure.retryAfterMs,
        rawBody = failure.rawBody, errorCode = failure.errorCode, requestId = failure.requestId, responseId = failure.responseId, text = text,
    )

    private fun modelMissing(failure: LlmException): Boolean = failure.httpStatus?.let { status ->
        ConnectionErrors.modelNotFound(status, listOfNotNull(failure.rawBody, failure.message, failure.errorCode).joinToString("\n"))
    } == true

    /** The message for [model] past its retirement [retired]. */
    fun textFor(model: String, retired: RetirementStatus): LlmErrorText {
        val r = retired.retirement
        val kind = when (r.plan) {
            RetirementPlan.FIRM -> LlmErrorText.Kind.MODEL_SWITCHED_OFF
            RetirementPlan.PLANNED_DAY -> LlmErrorText.Kind.MODEL_PLANNED_OFF_DAY
            RetirementPlan.PLANNED -> LlmErrorText.Kind.MODEL_PLANNED_OFF
        }
        return LlmErrorText(kind, listOfNotNull(r.maker.label, ModelNames.display(model), r.replacement?.let(ModelNames::display)), day = r.day.toString())
    }
}

/** [inner] for [model], whose failures say so when the model was retired ([RetiredModelErrors]). [clock] is the wall clock. */
class RetirementAwareChatModel(
    override val inner: ChatModel,
    private val baseUrl: String,
    private val model: String,
    private val clock: () -> Long = System::currentTimeMillis,
) : WrappingChatModel {
    override val format: ApiFormat get() = inner.format

    override fun stream(request: ChatRequest): Flow<ChatEvent> = inner.stream(request).catch { e ->
        throw RetiredModelErrors.explain(e, format, baseUrl, model, Instant.ofEpochMilli(clock())) ?: e
    }
}
