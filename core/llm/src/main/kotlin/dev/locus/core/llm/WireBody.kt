package dev.locus.core.llm

import kotlinx.coroutines.flow.StateFlow
import dev.locus.core.model.Message
import dev.locus.core.model.RequestFieldValues
import kotlinx.serialization.json.JsonObject

/**
 * The JSON body this model sends for [request], built by the adapter's own `buildBody`, the same
 * function its `stream` serialises. Read-only: no network, no credentials (those travel in headers
 * and are never part of the body). Null for models that don't speak HTTP JSON (on-device).
 *
 * Used by the "What was sent" viewer, which rebuilds a captured request on demand instead of
 * keeping serialised bodies around.
 */
fun ChatModel.wireBody(request: ChatRequest): JsonObject? = when (this) {
    is AnthropicChatModel -> buildBody(request)
    is OpenAiChatModel -> buildBody(request)
    is OpenAiResponsesModel -> buildBody(request)
    is GeminiChatModel -> buildBody(request)
    // An added field may hold a secret, and what was sent is shown and copied: its name only.
    is AddedFieldsChatModel -> inner.wireBody(request)?.let { RequestFieldValues.hidden(it, fields, format) }
    // A recording by its size: its sound is shown nowhere, and is too large to read for that.
    is RecordingsChatModel -> inner.wireBody(SoundParts.named(request.copy(messages = AudioInput.fitted(config, request.messages))))
    is WrappingChatModel -> inner.wireBody(request)
    else -> null
}

/** [messages] with the recordings this model's API can take and the rest held back ([AudioInput.fitted]), as it sends them itself. */
fun ChatModel.fitted(messages: List<Message>): List<Message> = when (this) {
    is RecordingsChatModel -> AudioInput.fitted(config, messages)
    is WrappingChatModel -> inner.fitted(messages)
    else -> messages
}

/**
 * A model that adds something around another one (scrubbing its errors, watching its limits, trying more keys) and sends
 * its requests as they are. Implement this rather than [ChatModel] for a wrapper, or [wireBody] can't see the request
 * and "What was sent" shows none of it.
 */
interface WrappingChatModel : ChatModel {
    val inner: ChatModel
    override val online: StateFlow<Boolean>? get() = inner.online
}
