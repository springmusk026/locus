package dev.locus.core.llm

import dev.locus.core.model.ProviderConfig
import io.ktor.client.HttpClient
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/** Why no speech came back, for the line the screen shows. */
enum class SpeechProblem {
    /** The voice's provider is gone, or can't be asked for speech. */
    NO_PROVIDER,

    /** No key saved, or it was refused (401, 403). */
    KEY,

    /** Out of credit or quota. */
    BALANCE,

    /** Rate limited, overloaded or a server error: may work in a moment. */
    BUSY,

    /** Nothing answered. */
    NETWORK,

    /** No whole answer in time. */
    TIMEOUT,

    /** An answer that isn't audio the phone can play, or is too large. */
    NOT_AUDIO,

    /** Its maker switched the speech model off (docs/design/model-retirements.md), and the provider no longer finds it. */
    RETIRED,

    /** Any other refusal: the address, model or voice name is wrong. */
    REFUSED,
    ;

    /** Whether the next reply may well work, so it's worth asking again. */
    val passing: Boolean get() = this == BUSY || this == NETWORK
}

/**
 * Speech that failed. [detail] is the provider's own short message, for Settings only: it may quote the text sent, so
 * it is never logged. There is no cause, for the same reason.
 */
class SpeechException(val problem: SpeechProblem, val detail: String? = null) : Exception(problem.name) {
    companion object {
        fun of(e: Exception): SpeechException = when (e) {
            is SpeechException -> e
            is LlmException -> SpeechException(problemOf(e.kind), e.message)
            is IOException -> SpeechException(SpeechProblem.NETWORK)
            else -> SpeechException(SpeechProblem.REFUSED)
        }

        private fun problemOf(kind: LlmFailure) = when (kind) {
            LlmFailure.AUTH -> SpeechProblem.KEY
            LlmFailure.QUOTA -> SpeechProblem.BALANCE
            LlmFailure.RATE_LIMIT, LlmFailure.OVERLOADED, LlmFailure.TRANSIENT -> SpeechProblem.BUSY
            LlmFailure.CONTEXT_OVERFLOW, LlmFailure.OTHER -> SpeechProblem.REFUSED
        }
    }
}

/**
 * Speech in OpenAI's format, `POST {base}/audio/speech` (docs/design/voice-mode.md, "Your own voice"), for any server
 * that speaks it. It sends only what they agree on: `model`, `input`, `voice` when there is one, and `response_format`,
 * whose default differs between them. `speed` isn't sent, since some refuse it; the player does that.
 */
class SpeechClient {
    /** Address and model of those that refused mp3 and take wav. */
    private val wavOnly: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** [text] as audio the phone can play, wholly in memory. Throws [SpeechException], [LlmException] or [IOException]. */
    suspend fun audio(http: HttpClient, provider: ProviderConfig, apiKey: String?, model: String, voice: String, text: String): ByteArray {
        val target = "${provider.baseUrl} $model"
        suspend fun ask(format: String) = request(http, provider, apiKey, body(model, voice, text, format))
        if (target in wavOnly) return ask(WAV)
        return try {
            ask(MP3)
        } catch (e: LlmException) {
            if (!refusesFormat(e)) throw e
            ask(WAV).also { wavOnly += target }
        }
    }

    private fun body(model: String, voice: String, text: String, format: String): JsonObject = buildJsonObject {
        put("model", model.trim())
        put("input", text)
        if (voice.isNotBlank()) put("voice", voice.trim())
        put("response_format", format)
    }

    private suspend fun request(http: HttpClient, provider: ProviderConfig, apiKey: String?, body: JsonObject): ByteArray {
        val base = provider.baseUrl.trimEnd('/')
        return http.preparePost("$base/audio/speech") {
            ProviderAuth.apply(this, base, apiKey)
            contentType(ContentType.Application.Json)
            setBody(LlmJson.encodeToString(JsonObject.serializer(), body))
        }.execute { response ->
            // A redirect isn't followed (it's a POST), so the key and the text go to this address only.
            if (!response.status.isSuccess()) {
                throw httpError(provider.name, response.status.value, response.start(MAX_ERROR).decodeToString(), response.retryAfterMs())
            }
            val audio = response.start(MAX_AUDIO + 1)
            if (audio.size > MAX_AUDIO || !SpeechAudio.isAudio(audio)) throw SpeechException(SpeechProblem.NOT_AUDIO)
            SpeechAudio.withSizes(audio)
        }
    }

    private suspend fun HttpResponse.start(max: Int): ByteArray = bodyAsChannel().readRemaining(max.toLong()).readByteArray()

    private fun refusesFormat(e: LlmException): Boolean =
        e.httpStatus in BAD_REQUEST && FORMAT_NAMED.containsMatchIn(e.rawBody ?: e.message.orEmpty())

    private companion object {
        const val MP3 = "mp3"
        const val WAV = "wav"
        const val MAX_ERROR = 2_000

        /** Far more than a piece of 200 characters takes, even as uncompressed 48 kHz stereo. */
        const val MAX_AUDIO = 8 * 1024 * 1024
        val BAD_REQUEST = setOf(400, 415, 422)
        val FORMAT_NAMED = Regex("""response.?format|\bmp3\b""", RegexOption.IGNORE_CASE)
    }
}

/** What an answer's first bytes say it is: servers' content types can't be relied on (OpenAI's is `application/octet-stream`). */
internal object SpeechAudio {
    /** MP3 (with or without ID3 tags) or ADTS AAC, WAV, FLAC or Ogg. */
    fun isAudio(b: ByteArray): Boolean =
        b.has(0, "ID3") || b.has(0, "fLaC") || b.has(0, "OggS") || isWav(b) ||
            (b.size > 2 && b[0] == SYNC && b[1].toInt() and SYNC_REST == SYNC_REST)

    /**
     * [b] with a WAV's `data` size corrected in place: servers that write the header before the audio is made leave 0 or
     * 0xFFFFFFFF there (Kokoro-FastAPI documents it), and a player would stop at once or not know the end.
     */
    fun withSizes(b: ByteArray): ByteArray {
        val little = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        var at = if (isWav(b)) RIFF_HEADER else b.size
        while (at + CHUNK_HEADER <= b.size) {
            val size = little.getInt(at + ID).toUInt().toLong()
            val left = b.size - at - CHUNK_HEADER
            if (b.has(at, "data")) {
                if (size == 0L || size > left) {
                    little.putInt(at + ID, left)
                    little.putInt(ID, b.size - CHUNK_HEADER)
                }
                break
            }
            // Chunks start at even positions.
            at = (at + CHUNK_HEADER + size + (size and 1)).coerceAtMost(b.size.toLong()).toInt()
        }
        return b
    }

    private fun isWav(b: ByteArray) = b.has(0, "RIFF") && b.has(CHUNK_HEADER, "WAVE")

    private fun ByteArray.has(at: Int, text: String) = size >= at + text.length && text.indices.all { this[at + it] == text[it].code.toByte() }

    /** An MPEG or ADTS frame starts with 11 set bits. */
    private const val SYNC = 0xFF.toByte()
    private const val SYNC_REST = 0xE0

    private const val RIFF_HEADER = 12

    /** A chunk's 4-letter name ([ID] bytes) and its size. */
    private const val CHUNK_HEADER = 8
    private const val ID = 4
}
