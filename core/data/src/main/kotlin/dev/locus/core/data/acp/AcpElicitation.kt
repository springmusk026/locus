package dev.locus.core.data.acp

import dev.locus.core.data.acp.AcpConnection.Companion.arr
import dev.locus.core.data.acp.AcpConnection.Companion.bool
import dev.locus.core.data.acp.AcpConnection.Companion.obj
import dev.locus.core.data.acp.AcpConnection.Companion.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * `elicitation/create` (agentclientprotocol.com/protocol/v1/elicitation, schema-v1.39.0): the agent asks the user
 * for structured information. Form mode carries a flat schema of [fields]; URL mode a [url] the user may open
 * out of band ([elicitationId] names it for `elicitation/complete`). Session-scoped requests carry [sessionId]
 * (and, tied to a tool call, [toolCallId]); request-scoped ones (before a session exists) carry [requestId] instead.
 */
data class AcpElicitation(
    val mode: Mode,
    val message: String,
    val sessionId: String? = null,
    val toolCallId: String? = null,
    val requestId: String? = null,
    /** The form's own title and description, when it gives them. */
    val title: String? = null,
    val description: String? = null,
    /** The form's fields in the agent's order: the ones Locus can show. */
    val fields: List<AcpElicitField> = emptyList(),
    /**
     * Required fields of a type Locus doesn't know (a future or `_` extension type): the spec forbids showing them
     * as a known control, so such a form can only be declined.
     */
    val unsupported: List<String> = emptyList(),
    val url: String? = null,
    val elicitationId: String? = null,
) {
    enum class Mode { FORM, URL }

    /** A form Locus can fill in: nothing required that it can't show. */
    val answerable: Boolean get() = mode == Mode.URL || unsupported.isEmpty()

    /**
     * The request itself asks for a password, token or key in its message, title or description, by the same words as a
     * field ([AcpElicitField.Text.secret], [SecretAsk]): whatever its fields are called, the answer is one.
     */
    val secret: Boolean get() = SecretAsk.level(listOf(message, title, description)) == SecretLevel.CERTAIN

    /**
     * How sure Locus is that the answer is a secret, from the request's own words and its text fields' ([SecretAsk]):
     * [SecretLevel.CERTAIN] when [secret] or any text field is, [SecretLevel.MAYBE] when only unsure words are there.
     */
    val secretLevel: SecretLevel get() =
        maxOf(SecretAsk.level(listOf(message, title, description)), fields.filterIsInstance<AcpElicitField.Text>().maxOfOrNull { it.secretLevel } ?: SecretLevel.NONE)

    /**
     * Whether the card masks [field] and warns: it asks for a secret itself, or the request does ([secret]) and [field]
     * is its only text field, so the answer can only go there (#829).
     */
    fun masks(field: AcpElicitField.Text): Boolean = field.secret || (secret && fields.count { it is AcpElicitField.Text } == 1 && field in fields)

    /** The URL's host, for the consent card ("github.com"); null when the URL has none. */
    val host: String? get() = url?.let { runCatching { java.net.URI(it).host }.getOrNull() }?.takeIf { it.isNotEmpty() }

    /**
     * Whether the URL's host needs a second look: Punycode (an internationalised name that may mimic another),
     * not https, or numeric. The card says so (the spec asks clients to warn about suspicious or ambiguous URLs).
     */
    val suspicious: Boolean get() {
        val u = url ?: return false
        val h = host ?: return true
        return h.split('.').any { it.startsWith("xn--", ignoreCase = true) } || !u.startsWith("https://", ignoreCase = true) || NUMERIC_HOST.matches(h)
    }

    /**
     * Whether the link may be opened: a web address (http or https, with a host), never another app's scheme
     * (`intent:`, `file:`, `content:`) or Locus's own sign-in return.
     */
    val openable: Boolean get() {
        val uri = url?.let { runCatching { java.net.URI(it) }.getOrNull() }
        return uri?.scheme?.lowercase() in WEB_SCHEMES && !uri?.host.isNullOrEmpty()
    }

    /** Each field's starting value: its schema default when it declares one, else empty. */
    fun defaults(): Map<String, AcpElicitValue> = fields.mapNotNull { f -> f.default?.let { f.name to it } }.toMap()

    /**
     * Why [values] can't be sent yet, by field name (empty: they can). Checks what the schema says: required
     * fields, string lengths, patterns and formats, number ranges and integers, choices and selection counts.
     */
    fun problems(values: Map<String, AcpElicitValue>): Map<String, AcpElicitProblem> =
        fields.mapNotNull { f -> f.problem(values[f.name])?.let { f.name to it } }.toMap()

    companion object {
        private val WEB_SCHEMES = setOf("http", "https")
        private val NUMERIC_HOST = Regex("""[0-9.]+|\[[0-9a-fA-F:.]+]""")

        /**
         * The request in [params], or null when it is malformed (no mode, form without a schema, URL without a
         * URL or id): the client answers -32602. [form] and [url] are the modes Locus advertised; another mode is
         * refused the same way, as the spec requires.
         */
        fun parse(params: JsonObject, form: Boolean, url: Boolean): AcpElicitation? {
            val message = params["message"].str().orEmpty()
            val sessionId = params["sessionId"].str()
            val toolCallId = params["toolCallId"].str()
            val requestId = (params["requestId"] as? JsonPrimitive)?.content
            if (sessionId == null && requestId == null) return null
            return when (params["mode"].str()) {
                "form" -> params["requestedSchema"].obj()?.takeIf { form }?.let { parseForm(it, message, sessionId, toolCallId, requestId) }
                "url" -> if (url) parseUrl(params, message, sessionId, toolCallId, requestId) else null
                else -> null
            }
        }

        /** A URL-mode request: null without the address or the id `elicitation/complete` will name. */
        private fun parseUrl(params: JsonObject, message: String, sessionId: String?, toolCallId: String?, requestId: String?): AcpElicitation? {
            val link = params["url"].str()?.takeIf { it.isNotBlank() }
            val id = params["elicitationId"].str()?.takeIf { it.isNotEmpty() }
            return if (link == null || id == null) null else AcpElicitation(Mode.URL, message, sessionId, toolCallId, requestId, url = link, elicitationId = id)
        }

        private fun parseForm(schema: JsonObject, message: String, sessionId: String?, toolCallId: String?, requestId: String?): AcpElicitation {
            val required = schema["required"].arr().mapNotNull { it.str() }.toSet()
            val fields = mutableListOf<AcpElicitField>()
            val unsupported = mutableListOf<String>()
            schema["properties"].obj().orEmpty().forEach { (name, element) ->
                val field = AcpElicitField.parse(name, element.obj() ?: JsonObject(emptyMap()), name in required)
                if (field != null) fields += field else if (name in required) unsupported += name
            }
            return AcpElicitation(
                Mode.FORM, message, sessionId, toolCallId, requestId,
                title = schema["title"].str(), description = schema["description"].str(),
                fields = fields, unsupported = unsupported,
            )
        }
    }
}

/** One value a form field holds; the wire forms of `ElicitationContentValue`. */
sealed interface AcpElicitValue {
    data class Text(val value: String) : AcpElicitValue
    data class Number(val value: Double) : AcpElicitValue
    data class Integer(val value: Long) : AcpElicitValue
    data class Bool(val value: Boolean) : AcpElicitValue
    data class Many(val values: List<String>) : AcpElicitValue

    fun toJson(): JsonElement = when (this) {
        is Text -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Integer -> JsonPrimitive(value)
        is Bool -> JsonPrimitive(value)
        is Many -> JsonArray(values.map(::JsonPrimitive))
    }

    /** Empty: nothing typed, picked or selected. */
    val empty: Boolean get() = (this is Text && value.isEmpty()) || (this is Many && values.isEmpty())
}

/** Why a field's value can't be sent. */
enum class AcpElicitProblem { REQUIRED, TOO_SHORT, TOO_LONG, PATTERN, EMAIL, URI, DATE, DATE_TIME, NOT_A_NUMBER, NOT_AN_INTEGER, TOO_SMALL, TOO_LARGE, NOT_AN_OPTION, TOO_FEW, TOO_MANY }

/** A choice in a single- or multi-select field: what is sent ([value]) and what is shown ([title]). */
data class AcpElicitOption(val value: String, val title: String, val description: String? = null)

/** One field of a form (an `ElicitationPropertySchema`), by its kind. */
sealed interface AcpElicitField {
    val name: String
    val title: String?
    val description: String?
    val required: Boolean
    val default: AcpElicitValue?

    /** The label to show: the field's title, else its name. */
    val label: String get() = title?.takeIf { it.isNotBlank() } ?: name

    /** A string; [format] is email, uri, date or date-time. */
    data class Text(
        override val name: String,
        override val title: String? = null,
        override val description: String? = null,
        override val required: Boolean = false,
        override val default: AcpElicitValue.Text? = null,
        val minLength: Int? = null,
        val maxLength: Int? = null,
        val pattern: String? = null,
        val format: String? = null,
    ) : AcpElicitField {
        /** Asks for a password, token or key by its name, title or description ([SecretAsk]): masked, and the card warns. */
        val secret: Boolean get() = secretLevel == SecretLevel.CERTAIN

        /** How sure Locus is that this field asks for a secret; only [SecretLevel.CERTAIN] masks it. */
        val secretLevel: SecretLevel get() = SecretAsk.level(listOf(name, title, description))
    }

    /** A single choice (a string with `enum` or titled `oneOf`). */
    data class Choice(
        override val name: String,
        override val title: String? = null,
        override val description: String? = null,
        override val required: Boolean = false,
        override val default: AcpElicitValue.Text? = null,
        val options: List<AcpElicitOption>,
    ) : AcpElicitField

    /** Several choices (an array of string `enum` items or titled `anyOf` items). */
    data class Multi(
        override val name: String,
        override val title: String? = null,
        override val description: String? = null,
        override val required: Boolean = false,
        override val default: AcpElicitValue.Many? = null,
        val options: List<AcpElicitOption>,
        val minItems: Int? = null,
        val maxItems: Int? = null,
    ) : AcpElicitField

    /** A number, or with [integer] a whole number, within [minimum]..[maximum] when given. */
    data class Number(
        override val name: String,
        override val title: String? = null,
        override val description: String? = null,
        override val required: Boolean = false,
        override val default: AcpElicitValue? = null,
        val integer: Boolean = false,
        val minimum: Double? = null,
        val maximum: Double? = null,
    ) : AcpElicitField

    /** Yes or no. */
    data class Bool(
        override val name: String,
        override val title: String? = null,
        override val description: String? = null,
        override val required: Boolean = false,
        override val default: AcpElicitValue.Bool? = null,
    ) : AcpElicitField

    /** Why [value] doesn't fit this field; null when it does (or it's empty and optional). */
    fun problem(value: AcpElicitValue?): AcpElicitProblem? {
        if (value == null || value.empty) return if (required) AcpElicitProblem.REQUIRED else null
        return when (this) {
            is Text -> if (value is AcpElicitValue.Text) textProblem(value.value) else AcpElicitProblem.REQUIRED
            is Choice -> if ((value as? AcpElicitValue.Text)?.value in options.map { it.value }) null else AcpElicitProblem.NOT_AN_OPTION
            is Multi -> multiProblem((value as? AcpElicitValue.Many)?.values.orEmpty())
            is Number -> numberProblem(value)
            is Bool -> if (value is AcpElicitValue.Bool) null else AcpElicitProblem.REQUIRED
        }
    }

    companion object {
        private val EMAIL = Regex("""[^@\s]+@[^@\s]+\.[^@\s]+""")
        private val DATE = Regex("""\d{4}-\d{2}-\d{2}""")
        private val DATE_TIME = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d+)?)?(Z|[+-]\d{2}:\d{2})""")

        private fun Text.textProblem(text: String): AcpElicitProblem? = shapeProblem(text) ?: formatProblem(text)

        /** Length and pattern. */
        private fun Text.shapeProblem(text: String): AcpElicitProblem? {
            val length = text.codePointCount(0, text.length)
            return when {
                minLength != null && length < minLength -> AcpElicitProblem.TOO_SHORT
                maxLength != null && length > maxLength -> AcpElicitProblem.TOO_LONG
                pattern != null && !AcpPattern.matches(pattern.orEmpty(), text) -> AcpElicitProblem.PATTERN
                else -> null
            }
        }

        /** The declared format: email, uri, date or date-time. */
        private fun Text.formatProblem(text: String): AcpElicitProblem? = when (format) {
            "email" -> AcpElicitProblem.EMAIL.takeUnless { EMAIL.matches(text) }
            "uri" -> AcpElicitProblem.URI.takeIf { runCatching { java.net.URI(text).scheme == null }.getOrDefault(true) }
            "date" -> AcpElicitProblem.DATE.takeUnless { DATE.matches(text) }
            "date-time" -> AcpElicitProblem.DATE_TIME.takeUnless { DATE_TIME.matches(text) }
            else -> null
        }

        private fun Multi.multiProblem(picked: List<String>): AcpElicitProblem? = when {
            picked.any { p -> options.none { it.value == p } } -> AcpElicitProblem.NOT_AN_OPTION
            minItems != null && picked.size < minItems -> AcpElicitProblem.TOO_FEW
            maxItems != null && picked.size > maxItems -> AcpElicitProblem.TOO_MANY
            else -> null
        }

        private fun Number.numberProblem(value: AcpElicitValue): AcpElicitProblem? {
            val n = when (value) {
                is AcpElicitValue.Integer -> value.value.toDouble()
                is AcpElicitValue.Number -> value.value
                else -> return AcpElicitProblem.NOT_A_NUMBER
            }
            return when {
                integer && value !is AcpElicitValue.Integer -> AcpElicitProblem.NOT_AN_INTEGER
                minimum != null && n < minimum -> AcpElicitProblem.TOO_SMALL
                maximum != null && n > maximum -> AcpElicitProblem.TOO_LARGE
                else -> null
            }
        }

        /**
         * The field [name] declares in [schema], or null for a type Locus doesn't know (the spec: never render
         * one as a known control). [required] comes from the form's `required` list.
         */
        fun parse(name: String, schema: JsonObject, required: Boolean): AcpElicitField? {
            val title = schema["title"].str()
            val description = schema["description"].str()
            return when (schema["type"].str()) {
                "string" -> {
                    val options = options(schema["oneOf"]) ?: schema["enum"].arr().mapNotNull { it.str() }.takeIf { it.isNotEmpty() }?.map { AcpElicitOption(it, it) }
                    val default = schema["default"].str()?.let(AcpElicitValue::Text)
                    if (options != null) {
                        Choice(name, title, description, required, default?.takeIf { d -> options.any { it.value == d.value } }, options)
                    } else {
                        Text(
                            name, title, description, required, default,
                            minLength = schema.int("minLength"), maxLength = schema.int("maxLength"),
                            pattern = schema["pattern"].str(), format = schema["format"].str(),
                        )
                    }
                }
                "number", "integer" -> {
                    val integer = schema["type"].str() == "integer"
                    val d = (schema["default"] as? JsonPrimitive)?.takeUnless { it.isString || it is JsonNull }
                    val default = if (integer) d?.longOrNull?.let(AcpElicitValue::Integer) else d?.doubleOrNull?.let(AcpElicitValue::Number)
                    Number(name, title, description, required, default, integer, schema.num("minimum"), schema.num("maximum"))
                }
                "boolean" -> Bool(name, title, description, required, schema["default"].bool()?.let(AcpElicitValue::Bool))
                "array" -> parseMulti(name, title, description, required, schema)
                else -> null
            }
        }

        /** A multi-select (an array of string options); null for any other array. */
        private fun parseMulti(name: String, title: String?, description: String?, required: Boolean, schema: JsonObject): Multi? {
            val items = schema["items"].obj()
            val options = items?.let { i ->
                options(i["anyOf"]) ?: i["enum"].arr().mapNotNull { it.str() }.takeIf { i["type"].str() == "string" && it.isNotEmpty() }?.map { AcpElicitOption(it, it) }
            }
            return options?.let { opts ->
                val default = schema["default"].arr().mapNotNull { it.str() }.filter { d -> opts.any { it.value == d } }.takeIf { (schema["default"] as? JsonArray) != null }
                Multi(name, title, description, required, default?.let(AcpElicitValue::Many), opts, schema.int("minItems"), schema.int("maxItems"))
            }
        }

        /** Titled options (`oneOf` / `anyOf` of `{const, title, description}`); null when absent. */
        private fun options(element: JsonElement?): List<AcpElicitOption>? =
            element.arr().mapNotNull { e ->
                val o = e.obj() ?: return@mapNotNull null
                val value = o["const"].str() ?: return@mapNotNull null
                AcpElicitOption(value, o["title"].str()?.takeIf { it.isNotBlank() } ?: value, o["description"].str())
            }.takeIf { it.isNotEmpty() }

        private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.toInt()

        private fun JsonObject.num(key: String): Double? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
    }
}

/** The user's answer to an elicitation: the three actions of `CreateElicitationResponse`. */
sealed interface AcpElicitAnswer {
    /** Submitted: [content] (empty for a URL the user agreed to open). */
    data class Accept(val content: Map<String, AcpElicitValue> = emptyMap()) : AcpElicitAnswer

    /** Explicitly said no. */
    data object Decline : AcpElicitAnswer

    /** Dismissed without choosing (also: Stop, the agent ending, Locus closing). */
    data object Cancel : AcpElicitAnswer

    fun toJson(): JsonObject = buildJsonObject {
        when (this@AcpElicitAnswer) {
            is Accept -> {
                put("action", "accept")
                if (content.isNotEmpty()) put("content", JsonObject(content.mapValues { it.value.toJson() }))
            }
            Decline -> put("action", "decline")
            Cancel -> put("action", "cancel")
        }
    }
}
