package dev.locus.core.llm

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Answers each POST with the next of [replies] (status and body; the last one repeats) and records it. Anything else
 * (the Models API's GET) is a 404, so capabilities come from the tables.
 */
class ScriptedServer(private val replies: List<Pair<Int, String>>) {
    val requests = mutableListOf<HttpRequestData>()
    val client = HttpClient(
        MockEngine { request ->
            if (request.method != HttpMethod.Post) return@MockEngine respond("", HttpStatusCode.NotFound)
            requests += request
            val (status, body) = replies[minOf(requests.size, replies.size) - 1]
            val type = if (status == 200) "text/event-stream" else "application/json"
            respond(ByteReadChannel(body), HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, type))
        },
    )

    fun body(i: Int): String = (requests[i].body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    fun json(i: Int): JsonObject = LlmJson.parseToJsonElement(body(i)).jsonObject

    fun betas(i: Int): List<String> = requests[i].headers["anthropic-beta"].orEmpty().split(',').filter { it.isNotEmpty() }
}

/** An Anthropic SSE stream of [data] events, each named by its own `type`. */
fun anthropicSse(vararg data: String): String =
    sse(*data.map { ((LlmJson.parseToJsonElement(it).jsonObject["type"]) as JsonPrimitive).content to it }.toTypedArray())

/** An Anthropic 400 `invalid_request_error` with [message]. */
fun anthropic400(message: String): Pair<Int, String> =
    400 to """{"type":"error","error":{"type":"invalid_request_error","message":${JsonPrimitive(message)}}}"""

/** A short successful reply: "Hi", `end_turn`. */
val anthropicHi: String = anthropicSse(
    """{"type":"message_start","message":{"id":"msg_1","role":"assistant","content":[],"usage":{"input_tokens":10,"output_tokens":0}}}""",
    """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
    """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hi"}}""",
    """{"type":"content_block_stop","index":0}""",
    """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
    """{"type":"message_stop"}""",
)
