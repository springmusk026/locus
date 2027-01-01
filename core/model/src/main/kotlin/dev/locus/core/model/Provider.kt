package dev.locus.core.model

import kotlinx.serialization.Serializable

/** The wire protocol an endpoint speaks. */
@Serializable
enum class ApiFormat {
    /** OpenAI Chat Completions: OpenAI, OpenRouter, Groq, Ollama, LM Studio, llama.cpp server, vLLM. */
    OPENAI_CHAT,

    /** OpenAI Responses API, stateless, with reasoning carried across tool calls. */
    OPENAI_RESPONSES,

    /**
     * The user's ChatGPT plan (Sign in with ChatGPT): the Responses API with an OAuth access token
     * instead of an API key, under the preview's request rules (no `max_output_tokens`, function
     * tools in a namespace). See developers.openai.com/siwc/token-sharing-open-source.
     */
    CHATGPT,

    /** Anthropic Messages API. */
    ANTHROPIC_MESSAGES,

    /**
     * Google's Gemini API in its own form (`models/{model}:streamGenerateContent?alt=sse`, key in
     * `x-goog-api-key`): usage with cached and thinking tokens, thought signatures sent back as received,
     * and `RetryInfo` on rate limits (core/llm `GeminiChatModel`;
     * https://aistudio.google.com/api-reference/generate-content). Gemini's OpenAI-compatible endpoint
     * (`…/v1beta/openai`) stays [OPENAI_CHAT].
     */
    GEMINI,

    /**
     * A model running on the phone itself. `model` is a LiteRT-LM model id from the on-device catalog,
     * or a GGUF file the user imported, run by llama.cpp (ids starting with [GGUF_MODEL_PREFIX]).
     */
    ON_DEVICE,
}

/** The Gemini API's own address ([ApiFormat.GEMINI]); its OpenAI-compatible endpoint is this plus `/openai`. */
const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"

/** On-device model ids of imported GGUF files ("gguf:qwen2.5-1.5b-instruct-q4_k_m"); see docs/design/llamacpp.md. */
const val GGUF_MODEL_PREFIX = "gguf:"

/** Whether an on-device model id names an imported GGUF file (run by llama.cpp) rather than a LiteRT-LM model. */
fun isGgufModel(modelId: String): Boolean = modelId.startsWith(GGUF_MODEL_PREFIX)

/** A model endpoint the user brought. The API key is stored separately, encrypted. */
@Serializable
data class ProviderConfig(
    val id: String,
    val name: String,
    val format: ApiFormat,
    val baseUrl: String,
    val model: String,
    /**
     * Reasoning effort as the provider spells it: Anthropic `output_config.effort`, OpenAI Responses
     * `reasoning.effort`, or Chat Completions `reasoning_effort` on the hosts that document it (see
     * [Effort.supports]). Blank sends none, so the model's own default applies: Anthropic says setting the
     * default "produces exactly the same behavior as omitting the `effort` parameter entirely" (`medium`
     * on Claude Opus 5.5 and Haiku 5.5, `high` on other Claude models), and OpenAI's current models default
     * to `medium`. Providers saved before blank meant this keep the level they stored.
     */
    val effort: String = "",
    val maxOutputTokens: Int = DEFAULT_OUTPUT_TOKENS,
    val requiresKey: Boolean = true,
    /** The model's context window in tokens, from its provider's model list or set by the user. */
    val contextWindow: Int? = null,
    /** Extra headers, proxy and trusted certificates for this provider (Settings → Models → provider → Network). */
    val network: ProviderNetwork = ProviderNetwork(),
    /**
     * Set when the settings were changed outside Locus ([EndpointSeal] broke), or when a restored backup has another
     * address for it than the one this phone's key was saved for: its key isn't sent until the user checks the address
     * and saves the provider again.
     */
    val addressUnconfirmed: Boolean = false,
    /**
     * The most tokens one reply may use, thinking included, as the user set it (Settings → Models → a provider →
     * Longest reply, #901); null: Locus's own limit, [maxOutputTokens], and none on Chat Completions.
     */
    val longestReply: Int? = null,
    /** The user wants fast mode where the model has it ([FastMode], #901): faster answers at a higher price. */
    val fast: Boolean = false,
) {
    /**
     * The output limit to send: [longestReply] when the user set one, but never more than a side job asked for
     * ([maxOutputTokens] below its default: a title, a summary).
     */
    val outputLimit: Int get() = when {
        longestReply == null -> maxOutputTokens
        maxOutputTokens == DEFAULT_OUTPUT_TOKENS -> longestReply
        else -> minOf(maxOutputTokens, longestReply)
    }

    /** ChatGPT providers sign in through the browser instead of taking a key. */
    val signsIn: Boolean get() = format == ApiFormat.CHATGPT

    /** With the one address a ChatGPT sign-in is for; any other provider as it is. */
    fun atSignInAddress(): ProviderConfig = if (signsIn) copy(baseUrl = CHATGPT_BASE_URL) else this

    /** Needs something from the user (a key or a sign-in) before it can answer. */
    val needsCredential: Boolean get() = requiresKey || signsIn

    companion object {
        /** [maxOutputTokens] when nothing sets it. */
        const val DEFAULT_OUTPUT_TOKENS = 64_000

        /** The smallest [longestReply] the editor takes: less leaves no room for an answer after a little thinking. */
        const val MIN_LONGEST_REPLY = 1_024

        /** Where a ChatGPT sign-in's token goes, and the only place it does. */
        const val CHATGPT_BASE_URL = "https://api.openai.com/v1"
    }
}

data class ProviderPreset(
    val name: String,
    val format: ApiFormat,
    val baseUrl: String,
    val model: String,
    val requiresKey: Boolean,
    val note: String,
)

object ProviderPresets {
    /**
     * The Azure OpenAI preset's name: Chat Completions on the resource's v1 API, its address and deployment entered in
     * their own fields ([AzureEndpoint], [AzureForm]), the key sent as `api-key`.
     */
    const val AZURE = "Azure OpenAI"

    /** Claude on Amazon Bedrock ([AnthropicCloud.Bedrock]): a region instead of an address, a Bedrock API key or AWS access keys. */
    const val BEDROCK = "Claude on Amazon Bedrock"

    /** Claude on Google Vertex AI ([AnthropicCloud.Vertex]): a project and location instead of an address, a service-account key. */
    const val VERTEX = "Claude on Google Vertex AI"

    /**
     * Anthropic's own API starts on Claude Opus 5.6, which its models overview recommends at Opus 5.5's price
     * (https://platform.claude.com/docs/en/models/overview, read 2026-12-22). Bedrock and Vertex stay on Opus 5.5:
     * Locus's Bedrock endpoint doesn't serve 5.6, and Vertex refuses it until data sharing is turned on.
     */
    val all = listOf(
        ProviderPreset("On this phone (Gemma 4, offline)", ApiFormat.ON_DEVICE, "", "gemma-4-e2b", false, "Runs fully on the phone, no internet or key needed. Downloads a 2.6 GB model once."),
        ProviderPreset("Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-6", true, "Claude models with your Anthropic API key."),
        ProviderPreset(BEDROCK, ApiFormat.ANTHROPIC_MESSAGES, "", "anthropic.claude-opus-5-5", true, "Claude through your AWS account. Enter the region, and a Bedrock API key or AWS access keys."),
        ProviderPreset(VERTEX, ApiFormat.ANTHROPIC_MESSAGES, "", "claude-opus-5-5", true, "Claude through your Google Cloud project. Enter the project ID and a service-account key."),
        ProviderPreset("ChatGPT (your plan)", ApiFormat.CHATGPT, ProviderConfig.CHATGPT_BASE_URL, "", false, "Sign in with ChatGPT and use your Plus or Pro plan. No API key needed."),
        ProviderPreset("OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "", true, "OpenAI models with your API key, over the Responses API (keeps reasoning between steps)."),
        ProviderPreset("Google Gemini", ApiFormat.GEMINI, GEMINI_BASE_URL, "", true, "Gemini models with a Google AI Studio key. Enter the model ID from ai.google.dev."),
        ProviderPreset(AZURE, ApiFormat.OPENAI_CHAT, "", "", true, "Your Azure OpenAI or Foundry resource. Enter the resource name (or endpoint) and the deployment name."),
        ProviderPreset("OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "", true, "Hundreds of models behind one key."),
        ProviderPreset("Groq", ApiFormat.OPENAI_CHAT, "https://api.groq.com/openai/v1", "", true, "Fast hosted open models."),
        ProviderPreset("Ollama (your network)", ApiFormat.OPENAI_CHAT, "http://192.168.1.10:11434/v1", "", false, "Replace the address with your computer's LAN IP."),
        ProviderPreset("LM Studio / llama.cpp (your network)", ApiFormat.OPENAI_CHAT, "http://192.168.1.10:1234/v1", "", false, "Any OpenAI-compatible server on your network."),
        ProviderPreset("Custom", ApiFormat.OPENAI_CHAT, "", "", true, "Any OpenAI-compatible endpoint."),
    )

    /**
     * Whether a provider is edited with the Azure fields (resource and deployment) instead of an address and a model:
     * one added from the Azure preset ([isNew], named as it), or one saved at exactly an Azure resource's v1 address.
     * One saved at another address on an Azure host (Foundry's `/models` inference path, an `/openai` root) keeps the
     * plain address field, so it stays as it is and can still be saved: the Azure fields would refuse or rewrite it.
     */
    fun editsAsAzure(config: ProviderConfig, isNew: Boolean): Boolean {
        val openAi = config.format == ApiFormat.OPENAI_CHAT || config.format == ApiFormat.OPENAI_RESPONSES
        return AzureOpenAi.matches(config) || (openAi && isNew && config.name == AZURE && config.baseUrl.isBlank())
    }

    /**
     * Which cloud's fields a provider is edited with, or null for the plain address field: one added from the Bedrock or
     * Vertex preset ([isNew], named as it, no address yet), or one saved at a Bedrock or Vertex address ([AnthropicCloud.parse]).
     */
    fun editsAsCloud(config: ProviderConfig, isNew: Boolean): CloudKind? {
        if (config.format != ApiFormat.ANTHROPIC_MESSAGES) return null
        return when (AnthropicCloud.parse(config.baseUrl)) {
            is AnthropicCloud.Bedrock -> CloudKind.BEDROCK
            is AnthropicCloud.Vertex -> CloudKind.VERTEX
            null -> when {
                !isNew || config.baseUrl.isNotBlank() -> null
                config.name == BEDROCK -> CloudKind.BEDROCK
                config.name == VERTEX -> CloudKind.VERTEX
                else -> null
            }
        }
    }

    /** The presets to offer when adding a provider: without "ChatGPT (your plan)" when [chatGptPlan] is false (the Play build). */
    fun offered(chatGptPlan: Boolean): List<ProviderPreset> = if (chatGptPlan) all else all.filterNot { it.format == ApiFormat.CHATGPT }
}

/** The cloud platforms Claude is offered on through the Messages adapter ([AnthropicCloud]). */
enum class CloudKind { BEDROCK, VERTEX }
