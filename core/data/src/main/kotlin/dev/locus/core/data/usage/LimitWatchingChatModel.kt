package dev.locus.core.data.usage

import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.LlmFailure
import dev.locus.core.llm.WrappingChatModel
import dev.locus.core.model.ApiFormat
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch

/**
 * Notes when [inner]'s provider refuses a request for a usage or spending limit ([LlmFailure.QUOTA]), with the reset
 * the error gave (the ChatGPT plan's `resets_at`, epoch seconds, else a `retry-after` on it), for Usage & limits. The
 * failure itself goes on as it was.
 */
internal class LimitWatchingChatModel(
    override val inner: ChatModel,
    private val providerId: String,
    private val hit: (providerId: String, resetsAtMs: Long?) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) : WrappingChatModel {
    override val format: ApiFormat get() = inner.format

    override fun stream(request: ChatRequest): Flow<ChatEvent> = inner.stream(request).catch { e ->
        if (e is LlmException && e.kind == LlmFailure.QUOTA) {
            hit(providerId, e.text?.resetsAt?.takeIf { it > 0 }?.let { it * MS_PER_SECOND } ?: e.retryAfterMs?.takeIf { it > 0 }?.let { clock() + it })
        }
        throw e
    }

    private companion object {
        const val MS_PER_SECOND = 1_000L
    }
}
