package dev.locus.core.llm

/**
 * A provider failure's message as data (docs/design/localization.md): which message, and the values in
 * it. [english] is the [LlmException.message] Locus writes, for logs, Diagnostics and reports; the chat
 * words the same message in the user's language from [kind] and [values] (feature/chat).
 *
 * [values] hold, in order, what each [Kind] names: most start with the provider's name.
 */
data class LlmErrorText(
    val kind: Kind,
    val values: List<String> = emptyList(),
    val resetsAt: Long? = null,
    /** For [Kind.MODEL_SWITCHED_OFF], [Kind.MODEL_PLANNED_OFF_DAY] and [Kind.MODEL_PLANNED_OFF]: the retirement day (ISO `2027-01-14`), which screens write in the user's format. */
    val day: String? = null,
) {

    enum class Kind {
        /** Provider, status, the provider's own words. */
        PROVIDER_WORDS,

        /** Provider (each status below names its own). */
        BAD_REQUEST,
        KEY_REFUSED,
        FORBIDDEN,
        NOT_FOUND,
        TIMED_OUT,
        TOO_LARGE,

        /** Provider, status (431, 494, or a 400 whose page says so): a gateway refused the request's headers. */
        HEADERS_TOO_LARGE,
        RATE_LIMITED,
        INTERNAL_ERROR,
        BAD_GATEWAY,
        UNAVAILABLE,
        GATEWAY_TIMEOUT,

        /** Provider, status (520, 521, 523). */
        GATEWAY_UNREACHABLE,
        GATEWAY_CONNECT_TIMEOUT,
        GATEWAY_MODEL_TIMEOUT,
        OVERLOADED,

        /** Provider, status. */
        SERVER_ERROR,

        /** Provider, status, the error page's title. */
        STATUS_TITLE,

        /** Provider, status. */
        STATUS,

        /** Provider, the provider's own words or code. */
        BILLING,

        /** Provider. */
        BILLING_NO_DETAIL,

        /** Provider, the provider's own words. */
        DAILY_QUOTA,

        /** Provider. */
        DAILY_QUOTA_NO_DETAIL,

        /** No values; [resetsAt] when ChatGPT said when it resets. */
        CHATGPT_LIMIT,
        CHATGPT_NOT_INCLUDED,
        CHATGPT_OUT_OF_CREDIT,
        CHATGPT_USAGE_UNAVAILABLE,
        CHATGPT_NOT_ELIGIBLE,
        CHATGPT_UNSUPPORTED,

        /** The request's part ChatGPT can't take. */
        CHATGPT_UNSUPPORTED_PARAM,

        /** ChatGPT's own words. */
        CHATGPT_UNSUPPORTED_MESSAGE,

        /** The request's part, ChatGPT's own words. */
        CHATGPT_UNSUPPORTED_PARAM_MESSAGE,
        CHATGPT_SIGN_IN_REFUSED,

        /** ChatGPT's own words. */
        CHATGPT_SIGN_IN_REFUSED_DETAIL,
        CHATGPT_ROUTE_NOT_SUPPORTED,
        CHATGPT_OVERLOADED,

        /** ChatGPT's own words. */
        CHATGPT_OVERLOADED_MESSAGE,
        CHATGPT_SERVER_ERROR,
        CHATGPT_TOO_MANY_REQUESTS,

        /** Provider, the error code. */
        RESPONSE_FAILED_CODE,

        /** ChatGPT's own words. */
        CHATGPT_REFUSED_DETAIL,
        CHATGPT_REFUSED,

        /** ChatGPT's own words. */
        CHATGPT_PLAN_UNAVAILABLE_DETAIL,
        CHATGPT_PLAN_UNAVAILABLE,

        /** Provider. */
        UNEXPLAINED,

        /** Provider, the request id. */
        UNEXPLAINED_WITH_ID,

        /** Provider, status: an empty message refused, also after Locus resent the chat in the strict content shape (#494). */
        EMPTY_CONTENT_REFUSED,

        /** The model's label: its reply was all reasoning, twice (core/agent, not an HTTP error). */
        REASONING_ONLY,

        /** The model's label: its reply had nothing in it, twice. */
        EMPTY_REPLY,

        /** The model's label: its reply reached the output limit before any answer. */
        OUTPUT_LIMIT_NO_ANSWER,

        /** Maker, model, replacement (left out when there is none), with [day]: the maker switched the model off on that day, and the request found no model (#781). */
        MODEL_SWITCHED_OFF,

        /** The same for a maker that planned to switch it off on that day, but said the day may change (#973). */
        MODEL_PLANNED_OFF_DAY,

        /** The same for a maker that planned to switch it off by the end of that month, and the request found no model. */
        MODEL_PLANNED_OFF,

        /** The model id: its tool call never fit the tool's strict schema (`schema_enforcement_failed`), also when asked again. */
        SCHEMA_FAILED,

        /** Provider, the stop reason: a reply with tool calls ended for a reason Locus doesn't know, so they weren't run. */
        UNKNOWN_STOP,

        /** The model id: the model needs the organization's or workspace's 30-day data retention, which is off. */
        DATA_RETENTION,

        /** The model id: Amazon Bedrock serves it in this region only through an inference profile (`global.`, `us.`), not by its bare id. */
        BEDROCK_PROFILE_NEEDED,

        /** The model id, the AWS region, the command that sets it: the model needs Bedrock's data retention mode `aws_review` there. */
        BEDROCK_DATA_RETENTION,

        /** The model id, the Google Cloud location: on Vertex AI the model needs data sharing with Anthropic there, which is off. */
        VERTEX_DATA_SHARING,

        /** Provider, the field, the provider's own words: it refused a field the user added to its requests (#898). */
        FIELD_REFUSED,

        /** Provider, the field: an added field with no saved value, so the request isn't sent without it. */
        FIELD_NO_VALUE,

        /** Provider, the field: an added field that is one of Locus's own, so the request isn't sent. */
        FIELD_OWNED,

        /** No values: the chat's imported on-device model isn't on this phone any more (core/ondevice). */
        IMPORTED_MODEL_DELETED,

        /** No values: the chat's on-device model is being deleted right now. */
        MODEL_BEING_DELETED,

        /** No values: a reply that was stopped still holds the engine of the phone's models. */
        MODEL_NOT_RESPONDING,

        /** The model's name, the memory it needs and the phone's, in GB: it can't be loaded here. */
        MODEL_TOO_LARGE,

        /** The model's name, its context in K: llama.cpp ran out of memory while loading it (core/ondevice `GgufErrors`). */
        MODEL_OUT_OF_MEMORY,

        /** The model's name, its architecture: Locus's llama.cpp doesn't know it. */
        MODEL_ARCH_UNSUPPORTED,

        /** The model's name: llama.cpp couldn't read its file. */
        MODEL_FILE_DAMAGED,
    }

    /** The message in English, exactly as [LlmException.message] has it. */
    val english: String = render()

    private fun render(v: List<String> = values): String = when (kind) {
        Kind.PROVIDER_WORDS -> "${v[0]} returned HTTP ${v[1]}: ${v[2]}"
        Kind.BAD_REQUEST -> "${v[0]} couldn't accept the request (HTTP 400)."
        Kind.KEY_REFUSED -> "${v[0]} didn't accept the API key (HTTP 401). Check it in Settings → Models and network."
        Kind.FORBIDDEN -> "${v[0]} refused the request (HTTP 403). The key may not have access to this model. Check it in Settings → Models and network."
        Kind.NOT_FOUND -> "${v[0]} couldn't find the model or the address (HTTP 404). Check the base URL and model in Settings → Models and network."
        Kind.TIMED_OUT -> "The request to ${v[0]} timed out (HTTP 408). Try again."
        Kind.TOO_LARGE -> "The request was too large for ${v[0]} (HTTP 413). Try a shorter message or fewer attachments."
        Kind.HEADERS_TOO_LARGE -> "${v[0]}'s gateway refused the request because its headers were too large (HTTP ${v[1]}). Check this provider's API key and custom headers in Settings → Models and network."
        Kind.RATE_LIMITED -> "${v[0]} is limiting how often requests can be made (HTTP 429). Wait a moment and try again."
        Kind.INTERNAL_ERROR -> "${v[0]} had an internal error (HTTP 500). This is usually temporary. Try again."
        Kind.BAD_GATEWAY -> "${v[0]}'s gateway got no valid answer from the model server (HTTP 502). This is usually temporary. Try again."
        Kind.UNAVAILABLE -> "${v[0]} is unavailable or overloaded right now (HTTP 503). This is usually temporary. Try again in a moment."
        Kind.GATEWAY_TIMEOUT -> "${v[0]}'s gateway timed out (HTTP 504). This is usually temporary. Try again."
        Kind.GATEWAY_UNREACHABLE -> "${v[0]}'s gateway couldn't reach the model server (HTTP ${v[1]}). This is usually temporary. Try again."
        Kind.GATEWAY_CONNECT_TIMEOUT -> "${v[0]}'s gateway timed out connecting to the model server (HTTP 522). This is usually temporary. Try again."
        Kind.GATEWAY_MODEL_TIMEOUT -> "${v[0]}'s gateway timed out waiting for the model (HTTP 524). This is usually temporary. Try again."
        Kind.OVERLOADED -> "${v[0]} is overloaded right now (HTTP 529). Try again in a moment."
        Kind.SERVER_ERROR -> "${v[0]} had a server error (HTTP ${v[1]}). This is usually temporary. Try again."
        Kind.STATUS_TITLE -> "${v[0]} returned HTTP ${v[1]} (${v[2]})."
        Kind.STATUS -> "${v[0]} returned HTTP ${v[1]}."
        Kind.BILLING -> billing(v[0], v[1])
        Kind.BILLING_NO_DETAIL -> billing(v[0], "out of credit")
        Kind.DAILY_QUOTA -> dailyQuota(v[0], v[1])
        Kind.DAILY_QUOTA_NO_DETAIL -> dailyQuota(v[0], "daily quota reached")
        Kind.CHATGPT_LIMIT -> ChatGptErrors.LIMIT_MESSAGE + ChatGptErrors.resetText(resetsAt)
        Kind.CHATGPT_NOT_INCLUDED -> "This ChatGPT plan doesn't include use in other apps like Locus. Check the plan in ChatGPT, or pick another model."
        Kind.CHATGPT_OUT_OF_CREDIT -> "ChatGPT: out of credit for this plan"
        Kind.CHATGPT_USAGE_UNAVAILABLE -> "ChatGPT couldn't check your plan's usage right now. Try again in a moment."
        Kind.CHATGPT_NOT_ELIGIBLE -> "This ChatGPT account or workspace can't use its plan in other apps. ChatGPT plan use needs Plus or Pro."
        Kind.CHATGPT_UNSUPPORTED -> unsupported(null, null)
        Kind.CHATGPT_UNSUPPORTED_PARAM -> unsupported(v[0], null)
        Kind.CHATGPT_UNSUPPORTED_MESSAGE -> unsupported(null, v[0])
        Kind.CHATGPT_UNSUPPORTED_PARAM_MESSAGE -> unsupported(v[0], v[1])
        Kind.CHATGPT_SIGN_IN_REFUSED -> SIGN_IN_REFUSED
        Kind.CHATGPT_SIGN_IN_REFUSED_DETAIL -> "$SIGN_IN_REFUSED (${v[0]})"
        Kind.CHATGPT_ROUTE_NOT_SUPPORTED -> "ChatGPT doesn't allow this request type with a plan sign-in."
        Kind.CHATGPT_OVERLOADED -> "ChatGPT is overloaded right now."
        Kind.CHATGPT_OVERLOADED_MESSAGE -> "ChatGPT is overloaded right now: ${v[0]}"
        Kind.CHATGPT_SERVER_ERROR -> "ChatGPT: the server had an error."
        Kind.CHATGPT_TOO_MANY_REQUESTS -> "ChatGPT: too many requests for now."
        Kind.RESPONSE_FAILED_CODE -> "${v[0]}: the response failed with “${v[1]}”."
        Kind.CHATGPT_REFUSED_DETAIL -> "ChatGPT refused the request: ${v[0]}"
        Kind.CHATGPT_REFUSED -> "ChatGPT refused the request (HTTP 403)."
        Kind.CHATGPT_PLAN_UNAVAILABLE_DETAIL -> "ChatGPT plan use is unavailable right now: ${v[0]}"
        Kind.CHATGPT_PLAN_UNAVAILABLE -> "ChatGPT plan use is unavailable right now (HTTP 503). Try again in a moment."
        Kind.UNEXPLAINED -> "${v[0]} ended the response with an error and gave no reason."
        Kind.UNEXPLAINED_WITH_ID -> "${v[0]} ended the response with an error and gave no reason (request id ${v[1]})."
        Kind.EMPTY_CONTENT_REFUSED ->
            "${v[0]} refused this chat because a message in it has no text (HTTP ${v[1]}). Locus left empty messages out and sent it " +
                "again in the strictest form, and it still refused. Another model can carry on with this chat, or start a new one."
        Kind.REASONING_ONLY -> "${v[0]} returned only its reasoning, no answer. Locus asked once more and got the same. Try again, or pick another model."
        Kind.EMPTY_REPLY -> "${v[0]} returned an empty reply. Locus asked once more and got the same. Try again, or pick another model."
        Kind.OUTPUT_LIMIT_NO_ANSWER -> "${v[0]} reached its output limit before it gave an answer, most likely while reasoning. Lower the reasoning effort, or pick another model."
        Kind.MODEL_SWITCHED_OFF, Kind.MODEL_PLANNED_OFF_DAY, Kind.MODEL_PLANNED_OFF -> retired(kind, v, day)
        Kind.SCHEMA_FAILED, Kind.UNKNOWN_STOP, Kind.DATA_RETENTION, Kind.BEDROCK_PROFILE_NEEDED, Kind.BEDROCK_DATA_RETENTION, Kind.VERTEX_DATA_SHARING -> anthropic(kind, v)
        Kind.FIELD_REFUSED, Kind.FIELD_NO_VALUE, Kind.FIELD_OWNED -> addedField(kind, v)
        Kind.IMPORTED_MODEL_DELETED, Kind.MODEL_BEING_DELETED, Kind.MODEL_NOT_RESPONDING, Kind.MODEL_TOO_LARGE,
        Kind.MODEL_OUT_OF_MEMORY, Kind.MODEL_ARCH_UNSUPPORTED, Kind.MODEL_FILE_DAMAGED -> onDevice(kind, v)
    }

    private companion object {
        /** The messages for an on-device model that can't answer in this chat (core/ondevice `OnDeviceRefusals`, `GgufErrors`). */
        fun onDevice(kind: Kind, v: List<String>): String = when (kind) {
            Kind.IMPORTED_MODEL_DELETED -> "This imported model was deleted. Pick another model for this chat."
            Kind.MODEL_BEING_DELETED -> "This model is being deleted. Pick another model for this chat."
            Kind.MODEL_NOT_RESPONDING ->
                "The model on this phone isn't responding: an earlier reply was stopped and still holds on to it. Pick another model that runs " +
                    "online, or open Locus's page in Android's settings, tap Force stop and open Locus again."
            Kind.MODEL_OUT_OF_MEMORY ->
                "Not enough memory to load ${v[0]} with ${v[1]}K of context. Close other apps, use a smaller quantisation, or pick another model."
            Kind.MODEL_ARCH_UNSUPPORTED -> "Locus's llama.cpp can't run ${v[0]} (architecture “${v[1]}”). Pick another model for this chat."
            Kind.MODEL_FILE_DAMAGED -> "${v[0]} looks damaged and couldn't be loaded. Delete it in Settings → Models and network and import it again."
            else ->
                "${v[0]} needs about ${v[1]} GB of memory and this phone has ${v[2]} GB. Android would stop Locus while loading it. " +
                    "Pick a smaller model or quantisation."
        }

        /** The messages about a field the user added to a provider's requests ([AddedFieldsChatModel], core/data `AddedFields`). */
        fun addedField(kind: Kind, v: List<String>): String = when (kind) {
            Kind.FIELD_REFUSED ->
                "${v[0]} refused a field you added to its requests: ${v[1]}. Change or remove it in Settings → Models and network, under Extra request fields. ${v[0]} said: ${v[2]}"
            Kind.FIELD_NO_VALUE ->
                "The field ${v[1]} you added to ${v[0]}'s requests has no saved value, so nothing was sent. Enter it again or remove it in Settings → Models and network, under Extra request fields."
            else ->
                "The field ${v[1]} you added to ${v[0]}'s requests is one Locus sets itself, so nothing was sent. Remove it in Settings → Models and network, under Extra request fields."
        }

        /** The messages for what Anthropic's API, Bedrock and Vertex send about Claude (core/llm `AnthropicFailures`). */
        fun anthropic(kind: Kind, v: List<String>): String = when (kind) {
            Kind.BEDROCK_PROFILE_NEEDED, Kind.BEDROCK_DATA_RETENTION, Kind.VERTEX_DATA_SHARING -> cloud(kind, v)
            Kind.SCHEMA_FAILED ->
                "${v[0]} couldn't write a tool call that fits the tool's format, and trying again didn't help. Nothing from that reply was run. " +
                    "Try again, reword the request, or pick another model."
            Kind.UNKNOWN_STOP -> "${v[0]} ended the reply in a way Locus doesn't know (${v[1]}), so its tool calls weren't run. Try again, or pick another model."
            else ->
                "${v[0]} only works with 30-day data retention, and it's off for this API key's organization or workspace. Turn it on in the " +
                    "Claude Console under Data retention, use a key from a workspace that has it, or switch to Claude Opus 5.5, which doesn't need it."
        }

        /** The messages for what Amazon Bedrock and Vertex AI refuse a Claude model for (core/llm `AnthropicFailures`). */
        fun cloud(kind: Kind, v: List<String>): String = when (kind) {
            Kind.BEDROCK_PROFILE_NEEDED ->
                "Amazon Bedrock can't run ${v[0]} by its bare ID in this region. In Settings → Models and network, put global. (any region) " +
                    "or us. (US regions only) in front of the model ID."
            Kind.BEDROCK_DATA_RETENTION ->
                "${v[0]} needs Amazon Bedrock's data retention mode set to aws_review in ${v[1]}. AWS then keeps prompts and replies " +
                    "for up to 30 days and may review them. Claude Opus 5.5 works without it. To set it, run: ${v[2]}"
            else ->
                "${v[0]} needs data sharing with Anthropic, and it's off. It gives Anthropic access to the prompts and replies for this model. " +
                    "To turn it on, enable the model in Google Cloud's Model Garden, then send Google's setPublisherModelConfig request for the " +
                    "location ${v[1]} with dataSharingEnabledProvider set to ANTHROPIC. Claude Opus 5.5 doesn't need it."
        }

        const val SIGN_IN_REFUSED = "ChatGPT didn't accept this sign-in. Sign in again in Settings → Models and network."

        fun billing(provider: String, detail: String) =
            "$provider: $detail\nThis is a billing or spend limit, not a rate limit, so Locus won't retry. " +
                "Add credits or raise the limit in your $provider account, then try again."

        fun dailyQuota(provider: String, detail: String) = "$provider: $detail\nThis is a daily quota, so retrying now won't help."

        /** "14 January 2027", the way Locus's English writes a day; null for a missing or unreadable [day]. */
        fun englishDay(day: String?, pattern: String): String? = day?.let { d ->
            runCatching { java.time.LocalDate.parse(d).format(java.time.format.DateTimeFormatter.ofPattern(pattern, java.util.Locale.ENGLISH)) }.getOrNull()
        }

        fun retired(kind: Kind, v: List<String>, day: String?): String {
            val what = when (kind) {
                Kind.MODEL_PLANNED_OFF -> "${v[0]} planned to switch off ${v[1]}${englishDay(day, "MMMM yyyy")?.let { " by the end of $it" }.orEmpty()}, $NOT_FOUND_NOW"
                Kind.MODEL_PLANNED_OFF_DAY -> "${v[0]} planned to switch off ${v[1]}${onDay(day)}, $NOT_FOUND_NOW"
                else -> "${v[0]} switched off ${v[1]}${onDay(day)}."
            }
            return what + (v.getOrNull(2)?.let { " Its replacement is $it." } ?: " Choose another model.")
        }

        private const val NOT_FOUND_NOW = "and it now says the model can't be found."

        private fun onDay(day: String?): String = englishDay(day, "d MMMM yyyy")?.let { " on $it" }.orEmpty()

        fun unsupported(param: String?, message: String?) =
            "ChatGPT's plan doesn't support part of this request${param?.let { " ($it)" }.orEmpty()}: ${message.orEmpty()}".trimEnd(':', ' ')
    }
}
