package dev.locus.core.data.acp

import dev.locus.core.data.acp.AcpConnection.Companion.arr
import dev.locus.core.data.acp.AcpConnection.Companion.bool
import dev.locus.core.data.acp.AcpConnection.Companion.long
import dev.locus.core.data.acp.AcpConnection.Companion.obj
import dev.locus.core.data.acp.AcpConnection.Companion.str
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * The parts of a session the composer and the header show: its options (model, effort, mode…), its usage,
 * the agent's earlier sessions, and what a prompt carries. Field names from schema/v1/schema.json at
 * release schema-v1.36.1 (2026-12-07); the legacy `models` field is from the unstable schema agents still
 * send (Codex, Kiro, Copilot on 2026-12-08).
 */

/**
 * ToolCallLocation: a file the tool reads or changes, and the 1-based line when the agent gives one.
 * Stored transcripts from before lines were kept hold a bare path; [Serializer] reads both.
 */
@Serializable(with = AcpLocation.Serializer::class)
data class AcpLocation(val path: String, val line: Int? = null) {
    companion object {
        fun parse(element: JsonElement): AcpLocation? = element.obj()?.let { o ->
            o["path"].str()?.takeIf { it.isNotBlank() }?.let { AcpLocation(it, o["line"].long()?.toInt()?.takeIf { line -> line > 0 }) }
        }
    }

    internal object Serializer : KSerializer<AcpLocation> {
        override val descriptor: SerialDescriptor = JsonElement.serializer().descriptor

        override fun deserialize(decoder: Decoder): AcpLocation {
            val element = (decoder as JsonDecoder).decodeJsonElement()
            return (element as? JsonPrimitive)?.takeIf { it.isString }?.let { AcpLocation(it.content) } ?: parse(element) ?: AcpLocation("")
        }

        override fun serialize(encoder: Encoder, value: AcpLocation) {
            (encoder as JsonEncoder).encodeJsonElement(
                buildJsonObject {
                    put("path", value.path)
                    value.line?.let { put("line", it) }
                },
            )
        }
    }
}

/** One value of a select option ([AcpConfigOption]); [group] is the name of the group it's listed under, if any. */
data class AcpConfigChoice(val value: String, val name: String, val description: String? = null, val group: String? = null)

/**
 * SessionConfigOption: a setting the agent offers for the session, a select (model, effort, mode…) or a
 * boolean (fast mode). [category] is the schema's UX hint ("model", "thought_level", "mode", "speed",
 * "model_config", or the agent's own word). [legacy]: made from the unstable `models` field, set with
 * `session/set_model` rather than `session/set_config_option`.
 */
data class AcpConfigOption(
    val id: String,
    val name: String,
    val description: String? = null,
    val category: String? = null,
    val boolean: Boolean = false,
    /** A select's current value id, or "true"/"false" for a boolean. */
    val current: String,
    val choices: List<AcpConfigChoice> = emptyList(),
    val legacy: Boolean = false,
) {
    val on: Boolean get() = boolean && current == "true"

    /** The current value's name, for the chip ("Opus 5.5", "High"). */
    val currentName: String get() = choices.firstOrNull { it.value == current }?.name ?: current

    fun with(value: String) = copy(current = value)

    companion object {
        const val MODEL = "model"
        const val THOUGHT_LEVEL = "thought_level"
        const val MODE = "mode"

        /** The id of the option made from the legacy `models` field. */
        const val LEGACY_MODEL_ID = "locus-legacy-model"

        /** `configOptions`: unknown kinds and malformed entries are skipped (x-deserialize-skip-invalid-items). */
        fun parseAll(element: JsonElement?): List<AcpConfigOption> = element.arr().mapNotNull { parse(it) }

        private fun parse(element: JsonElement): AcpConfigOption? {
            val o = element.obj()
            val id = o?.get("id").str()
            if (o == null || id == null) return null
            val base = AcpConfigOption(id, o["name"].str() ?: id, o["description"].str(), o["category"].str(), current = "")
            return when (o["type"].str()) {
                "boolean" -> o["currentValue"].bool()?.let { base.copy(boolean = true, current = it.toString()) }
                "select" -> o["currentValue"].str()?.let { current ->
                    val choices = choices(o["options"]).distinctBy { it.value }
                    base.copy(current = current, choices = choices).takeIf { choices.isNotEmpty() }
                }
                else -> null
            }
        }

        /** SessionConfigSelectOptions: a flat list of options, or groups of them. */
        private fun choices(element: JsonElement?): List<AcpConfigChoice> = element.arr().flatMap { e ->
            val o = e.obj() ?: return@flatMap emptyList()
            if (o["group"] != null && o["options"] != null) {
                val group = o["name"].str()
                o["options"].arr().mapNotNull { choice(it, group) }
            } else {
                listOfNotNull(choice(o, null))
            }
        }

        private fun choice(element: JsonElement, group: String?): AcpConfigChoice? {
            val o = element.obj()
            val value = o?.get("value").str()
            if (o == null || value == null) return null
            return AcpConfigChoice(value, o["name"].str() ?: value, o["description"].str()?.takeIf { it.isNotBlank() }, group)
        }

        /**
         * The unstable SessionModelState (`models`: `currentModelId`, `availableModels`), as a model option. Used
         * only when the agent sends no `configOptions` of category model (Kiro on 2026-12-08 sends only this).
         */
        fun legacyModels(element: JsonElement?): AcpConfigOption? {
            val o = element.obj()
            val current = o?.get("currentModelId").str()
            if (o == null || current == null) return null
            val choices = o["availableModels"].arr().mapNotNull { m ->
                val mo = m.obj() ?: return@mapNotNull null
                val id = mo["modelId"].str() ?: return@mapNotNull null
                AcpConfigChoice(id, mo["name"].str() ?: id, mo["description"].str()?.takeIf { it.isNotBlank() })
            }.distinctBy { it.value }
            // One model is no choice.
            return AcpConfigOption(LEGACY_MODEL_ID, "Model", category = MODEL, current = current, choices = choices, legacy = true).takeIf { choices.size > 1 }
        }

        /** What the session offers: its `configOptions`, else a model option from `models`. */
        fun of(result: JsonObject?): List<AcpConfigOption> {
            val options = parseAll(result?.get("configOptions"))
            if (options.any { it.category == MODEL }) return options
            return options + listOfNotNull(legacyModels(result?.get("models")))
        }
    }
}

/** UsageUpdate: tokens in the context now ([used]) of the window's [size]; the session's cost so far when the agent knows it. */
data class AcpUsage(val used: Long, val size: Long, val cost: Double? = null, val currency: String? = null) {
    val fraction: Float? get() = size.takeIf { it > 0 }?.let { (used.toFloat() / it).coerceIn(0f, 1f) }

    companion object {
        fun parse(o: JsonObject): AcpUsage? {
            val used = o["used"].long()
            val size = o["size"].long()
            if (used == null || size == null) return null
            val cost = o["cost"].obj()
            val amount = (cost?.get("amount") as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toDoubleOrNull()
            return AcpUsage(used.coerceAtLeast(0), size.coerceAtLeast(0), amount, cost?.get("currency").str())
        }
    }
}

/** SessionInfo from `session/list`: one of the agent's earlier sessions. [locked]: its chat is locked, so the title is left out. */
data class AcpSessionInfo(val sessionId: String, val cwd: String, val title: String?, val updatedAt: String?, val locked: Boolean = false) {
    companion object {
        fun parseAll(element: JsonElement?): List<AcpSessionInfo> = element.arr().mapNotNull { e ->
            val o = e.obj() ?: return@mapNotNull null
            val id = o["sessionId"].str() ?: return@mapNotNull null
            AcpSessionInfo(id, o["cwd"].str().orEmpty(), o["title"].str()?.takeIf { it.isNotBlank() }, o["updatedAt"].str())
        }
    }
}

/** One page of `session/list`; [next] is the cursor for the page after it. */
data class AcpSessionPage(val sessions: List<AcpSessionInfo>, val next: String?)

/** What session/new, session/load or session/resume answered: the session's modes and options. */
data class AcpSessionStart(val sessionId: String, val modes: AcpModes?, val options: List<AcpConfigOption> = emptyList()) {
    companion object {
        fun of(sessionId: String, result: JsonObject?) = AcpSessionStart(sessionId, AcpModes.parse(result?.get("modes")), AcpConfigOption.of(result))
    }
}

/** A ContentBlock in a prompt. */
sealed interface AcpPromptBlock {
    fun toJson(): JsonObject

    data class Text(val text: String) : AcpPromptBlock {
        override fun toJson() = buildJsonObject {
            put("type", "text")
            put("text", text)
        }
    }

    /** A file the agent can read itself (ResourceLink): every agent must take these. */
    data class Link(val uri: String, val name: String, val mimeType: String? = null, val size: Long? = null) : AcpPromptBlock {
        override fun toJson() = buildJsonObject {
            put("type", "resource_link")
            put("uri", uri)
            put("name", name)
            mimeType?.let { put("mimeType", it) }
            size?.let { put("size", it) }
        }
    }

    /** A file's text in the prompt (EmbeddedResource with TextResourceContents): only when the agent takes embeddedContext. */
    data class Resource(val uri: String, val text: String, val mimeType: String? = null) : AcpPromptBlock {
        override fun toJson() = buildJsonObject {
            put("type", "resource")
            put(
                "resource",
                buildJsonObject {
                    put("uri", uri)
                    put("text", text)
                    mimeType?.let { put("mimeType", it) }
                },
            )
        }
    }

    /** A recording (AudioContent), base64: only when the agent takes audio. */
    data class Audio(val data: String, val mimeType: String) : AcpPromptBlock {
        override fun toJson() = buildJsonObject {
            put("type", "audio")
            put("data", data)
            put("mimeType", mimeType)
        }
    }

    /** A picture (ImageContent), base64: only when the agent takes images. */
    data class Image(val data: String, val mimeType: String) : AcpPromptBlock {
        override fun toJson() = buildJsonObject {
            put("type", "image")
            put("data", data)
            put("mimeType", mimeType)
        }
    }
}
