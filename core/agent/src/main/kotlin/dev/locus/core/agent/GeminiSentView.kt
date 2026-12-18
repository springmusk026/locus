package dev.locus.core.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * A Gemini `generateContent` body ([dev.locus.core.model.ApiFormat.GEMINI]) in [SentView]'s sections: the
 * `systemInstruction`'s text, the `contents` turns with their own roles (`user`, `model`), and the
 * `functionDeclarations` of `tools`.
 */
internal object GeminiSentView {
    private val pretty = Json { prettyPrint = true }

    fun system(body: JsonObject): String =
        ((body["systemInstruction"] as? JsonObject)?.get("parts") as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.str("text") }.joinToString("\n\n")

    fun messages(body: JsonObject): List<SentMessage> = (body["contents"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { content ->
        SentMessage(content.str("role").orEmpty(), (content["parts"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map(::block))
    }

    fun tools(body: JsonObject): List<SentTool> = (body["tools"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.flatMap { tool ->
        (tool["functionDeclarations"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { fn ->
            SentTool(fn.str("name").orEmpty(), fn.str("description").orEmpty(), prettyOf(fn["parametersJsonSchema"] ?: fn["parameters"]))
        }
    }

    private fun block(part: JsonObject): SentBlock {
        val call = part["functionCall"] as? JsonObject
        val response = part["functionResponse"] as? JsonObject
        val thought = (part["thought"] as? JsonPrimitive)?.booleanOrNull == true
        return when {
            call != null -> SentBlock.ToolCall(call.str("name").orEmpty(), call.str("id").orEmpty(), prettyOf(call["args"]))
            response != null -> {
                val result = response["response"] as? JsonObject
                val error = result?.get("error")
                SentBlock.ToolResult(response.str("id").orEmpty(), text(error ?: result?.get("output") ?: result), error != null)
            }
            part["inlineData"] is JsonObject -> SentBlock.Attachment((part["inlineData"] as JsonObject).str("data").orEmpty())
            part.str("text") != null && !thought -> SentBlock.Text(part.str("text").orEmpty())
            else -> SentBlock.Other(if (thought) "thought" else part.keys.firstOrNull { it != "thoughtSignature" } ?: "part", prettyOf(part))
        }
    }

    private fun text(e: JsonElement?): String = (e as? JsonPrimitive)?.contentOrNull ?: prettyOf(e)

    private fun prettyOf(e: JsonElement?): String = e?.let { pretty.encodeToString(JsonElement.serializer(), it) }.orEmpty()

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
}
