package dev.locus.core.llm

import dev.locus.core.model.AudioHold
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.sound
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * Sends a request with the recordings [config]'s API can take, and once more without their sound when the server refuses
 * it (docs/design/audio-files.md, "What is sent"). Around every provider's model, so each adapter only writes its shape.
 */
internal class RecordingsChatModel(override val inner: ChatModel, internal val config: ProviderConfig) : WrappingChatModel {
    override val format = inner.format

    /**
     * The reply to a request whose recordings [config]'s API can take ([AudioInput.fitted]). Refused with them in it (an unknown
     * model on a server that doesn't know the field, a file it can't decode), it goes once more with a note for each, so
     * the chat goes on and the model says what it couldn't hear. An error that names audio is remembered for half an hour
     * ([RejectedFields]); any other only costs the second try.
     */
    override fun stream(request: ChatRequest): Flow<ChatEvent> {
        val sending = AudioInput.fitted(config, request)
        val types = sending.messages.flatMap { m -> m.attachments.mapNotNull { it.sound?.type } }.toSet()
        if (types.isEmpty()) return inner.stream(sending)
        return flow {
            var begun = false
            var refused = false
            try {
                inner.stream(sending).collect {
                    begun = true
                    emit(it)
                }
            } catch (e: LlmException) {
                if (begun || !mayBeAudio(e)) throw e
                if (namesAudio(e)) types.forEach { RejectedFields.reject(config, RejectedFields.Field.AUDIO, it.format) }
                refused = true
            }
            if (refused) emitAll(inner.stream(sending.copy(messages = AudioInput.without(sending.messages, AudioHold.REFUSED))))
        }
    }

    /** A refusal of the request itself that isn't about its length, the key or the bill. */
    private fun mayBeAudio(e: LlmException): Boolean =
        e.kind == LlmFailure.OTHER && !ContextOverflow.isOverflow(e) && (e.httpStatus in REFUSED || e.httpStatus == NOT_FOUND && namesAudio(e))

    /** The error is about sound the model or server doesn't take, not about this one file. */
    private fun namesAudio(e: LlmException): Boolean =
        FieldRefusal.refuses(e.rawBody ?: e.message.orEmpty(), values = true) { AUDIO.containsMatchIn(it) } ||
            NO_ENDPOINT.containsMatchIn(e.rawBody ?: e.message.orEmpty())

    private companion object {
        const val NOT_FOUND = 404

        /** Bad request, too large, unsupported media type, unprocessable. */
        val REFUSED = setOf(400, 413, 415, 422)
        val AUDIO = Regex("""audio""", RegexOption.IGNORE_CASE)

        /** OpenRouter, when no upstream provider of the model takes sound: "No endpoints found that support input audio". */
        val NO_ENDPOINT = Regex("""no endpoints found that support [^.]*audio""", RegexOption.IGNORE_CASE)
    }
}
