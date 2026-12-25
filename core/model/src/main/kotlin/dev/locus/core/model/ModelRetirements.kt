package dev.locus.core.model

import java.net.URI
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * A model maker that publishes retirement dates for its own API, and the hosts and formats where those dates
 * apply. Clouds and resellers (Azure, Bedrock, Vertex, OpenRouter) set their own dates, local servers have none,
 * and the ChatGPT plan sign-in isn't the API, so none of them is here.
 */
enum class ModelMaker(
    val label: String,
    val source: String,
    private val hosts: Set<String>,
    private val formats: Set<ApiFormat>,
    /** Its hosts that carry a customer's own name, matched whole. */
    private val namedHosts: Regex? = null,
) {
    OPENAI(
        "OpenAI",
        "https://developers.openai.com/api/docs/deprecations",
        setOf("api.openai.com"),
        setOf(ApiFormat.OPENAI_CHAT, ApiFormat.OPENAI_RESPONSES),
    ),
    ANTHROPIC(
        "Anthropic",
        "https://platform.claude.com/docs/en/about-claude/model-deprecations",
        setOf("api.anthropic.com"),
        setOf(ApiFormat.ANTHROPIC_MESSAGES),
    ),
    MOONSHOT(
        "Moonshot AI",
        "https://platform.kimi.ai/docs/pricing/chat",
        setOf("api.moonshot.ai", "api.moonshot.cn"),
        setOf(ApiFormat.OPENAI_CHAT, ApiFormat.ANTHROPIC_MESSAGES),
    ),

    /**
     * Model Studio's pay-as-you-go addresses (https://www.alibabacloud.com/help/en/model-studio/base-url, read
     * 2026-12-25): the shared DashScope hosts, and a workspace's own or the trial one in each region. Not the Coding
     * Plan's and Token Plan's: a retirement covers those only where its announcement says so.
     */
    ALIBABA(
        "Alibaba Cloud",
        "https://www.alibabacloud.com/help/en/model-studio/model-depreciation",
        setOf("dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com", "dashscope-us.aliyuncs.com", "cn-hongkong.dashscope.aliyuncs.com"),
        setOf(ApiFormat.OPENAI_CHAT, ApiFormat.OPENAI_RESPONSES, ApiFormat.ANTHROPIC_MESSAGES),
        Regex("(?!token-plan\\.)[a-z0-9-]+\\.[a-z0-9-]+\\.maas\\.aliyuncs\\.com"),
    ),
    ;

    /** Whether a provider of [format] at [baseUrl] is this maker's own API. */
    fun serves(format: ApiFormat, baseUrl: String): Boolean {
        val uri = runCatching { URI(baseUrl.trim()) }.getOrNull() ?: return false
        val host = uri.host?.lowercase().orEmpty()
        return format in formats && uri.scheme.equals("https", ignoreCase = true) && (host in hosts || namedHosts?.matches(host) == true)
    }
}

/** Whether the maker named a firm day, a day that may still change, or only said it plans to retire the model by the end of a month. */
enum class RetirementPlan { FIRM, PLANNED_DAY, PLANNED }

/**
 * One model's retirement on its maker's own API: [day] (a UTC calendar day), the model the maker points to
 * ([replacement]; null when it names none, or none that does the same job in Locus), and whether the day is firm.
 * A model with a day is off, or planned to be, from 00:00 UTC on [day]; one planned by a month's end is due by the
 * end of [day], so "after" starts at 00:00 UTC the next day ([offAt]).
 */
data class ModelRetirement(val maker: ModelMaker, val day: LocalDate, val replacement: String?, val plan: RetirementPlan) {
    val offAt: Instant get() = (if (plan == RetirementPlan.PLANNED) day.plusDays(1) else day).atStartOfDay(ZoneOffset.UTC).toInstant()
}

enum class RetirementPhase { BEFORE, AFTER }

/** [retirement] seen at one moment: before or after [ModelRetirement.offAt], and whether it is near enough to warn about. */
data class RetirementStatus(val retirement: ModelRetirement, val phase: RetirementPhase, val warn: Boolean) {
    val after: Boolean get() = phase == RetirementPhase.AFTER
}

/**
 * Models their makers retire, by (format, address, model id), with a clock passed in (docs/design/model-retirements.md).
 *
 * An id matches only as listed, with or without its date suffix where the maker lists both, in any case: never by
 * prefix, so `gpt-4o-audio-preview`, `tts-1-1106` and `gpt-4.1-nano` are not `gpt-4o` or `gpt-4.1`. Only on
 * the maker's own API ([ModelMaker.serves]).
 *
 * Nothing here switches a model: screens say so and offer [ModelRetirement.replacement] when there is one, and only
 * a tap changes it. Settings → Voice looks the user's own voice up here too ([OwnVoice]).
 * No Gemini rows: Google routes retired ids to their replacements, and calls the 3.1 Flash-Lite date the earliest
 * possible one.
 */
object ModelRetirements {
    /** How long before [ModelRetirement.offAt] the chat and Settings start to warn. */
    val NOTICE: Duration = Duration.ofDays(60)

    private fun firm(maker: ModelMaker, day: String, replacement: String?, vararg ids: String) =
        ids.map { it to ModelRetirement(maker, LocalDate.parse(day), replacement, RetirementPlan.FIRM) }

    /**
     * OpenAI's deprecations page (https://developers.openai.com/api/docs/deprecations, read 2026-12-22): the GPT-4o and
     * GPT-4.1 lines on 2027-01-14; GPT-5.4 nano, GPT-5.1 and GPT-5.3 Codex on 2027-04-01; GPT-5, GPT-5 mini, nano and
     * pro, o3 and o3-pro switched off on 2026-12-11.
     */
    private val OPENAI = firm(
        ModelMaker.OPENAI, "2027-01-14", "gpt-6-luna",
        "gpt-4o", "gpt-4o-2024-08-06", "gpt-4o-2024-11-20", "gpt-4o-mini", "gpt-4o-mini-2024-07-18",
        "gpt-4.1", "gpt-4.1-2025-04-14", "gpt-4.1-mini", "gpt-4.1-mini-2025-04-14",
    ) + firm(ModelMaker.OPENAI, "2027-04-01", "gpt-6-luna", "gpt-5.4-nano", "gpt-5.4-nano-2026-03-17") +
        firm(ModelMaker.OPENAI, "2027-04-01", "gpt-6.2-sol", "gpt-5.1", "gpt-5.1-2025-11-13", "gpt-5.3-codex") +
        firm(
            ModelMaker.OPENAI, "2026-12-11", "gpt-6.2-sol",
            "gpt-5", "gpt-5-2025-08-07", "gpt-5-pro", "gpt-5-pro-2025-10-06", "o3", "o3-2025-04-16", "o3-pro", "o3-pro-2025-06-10",
        ) +
        firm(ModelMaker.OPENAI, "2026-12-11", "gpt-6.1-terra", "gpt-5-mini", "gpt-5-mini-2025-08-07") +
        firm(ModelMaker.OPENAI, "2026-12-11", "gpt-6-luna", "gpt-5-nano", "gpt-5-nano-2025-08-07")

    /**
     * The same page, read 2026-12-25: the speech models on 2027-01-06. It points to gpt-realtime-2.1-mini, which
     * "can't run on /v1/audio/speech", the only speech Locus asks for, so there is nothing to switch to.
     */
    private val OPENAI_SPEECH = firm(
        ModelMaker.OPENAI, "2027-01-06", null,
        "tts-1", "tts-1-hd", "gpt-4o-mini-tts", "gpt-4o-mini-tts-2025-03-20", "gpt-4o-mini-tts-2025-12-15",
    )

    /**
     * Anthropic's model deprecations page (https://platform.claude.com/docs/en/about-claude/model-deprecations, read
     * 2026-12-22): Claude Opus 4.5 retires on 2027-01-22, and Claude Sonnet 4.5 was retired on 2026-11-30. For
     * Opus 4.5 the page says to move to Claude Opus 5.6, or to Opus 5.5 without 30-day data retention, which Opus 5.6
     * needs; a refusal for that says so and names Opus 5.5 (AnthropicFailures).
     */
    private val ANTHROPIC = firm(ModelMaker.ANTHROPIC, "2027-01-22", "claude-opus-5-6", "claude-opus-4-5", "claude-opus-4-5-20251101") +
        firm(ModelMaker.ANTHROPIC, "2026-11-30", "claude-sonnet-5-6", "claude-sonnet-4-5", "claude-sonnet-4-5-20250929")

    /**
     * Moonshot AI's pricing and models pages (https://platform.kimi.ai/docs/pricing/chat and https://platform.kimi.ai/docs/models,
     * read 2026-12-22): "We plan to retire all K2 series models by the end of December 2026". A plan, not a day.
     */
    private val MOONSHOT = listOf("kimi-k2.6", "kimi-k2.7-code", "kimi-k2.7-code-highspeed").map {
        it to ModelRetirement(ModelMaker.MOONSHOT, LocalDate.parse("2026-12-31"), "kimi-k3.1-pro", RetirementPlan.PLANNED)
    }

    private fun alibaba(day: String, vararg ids: String) =
        ids.map { it.lowercase() to ModelRetirement(ModelMaker.ALIBABA, LocalDate.parse(day), null, RetirementPlan.PLANNED_DAY) }

    /**
     * Alibaba Cloud Model Studio's model offline page (https://www.alibabacloud.com/help/en/model-studio/model-depreciation,
     * read 2026-12-25, last updated 2026-12-07): both days are "subject to the actual change time", and no replacement is
     * named. Of the second day's long list, only the models that answer a chat: the others (images, video, speech,
     * embeddings) can't be chosen in Locus. `qwen3.6-flash` isn't here: it goes only for the US deployment mode, which
     * an address doesn't tell.
     */
    private val ALIBABA = alibaba("2027-01-19", "qwen3.5-plus", "qwen3.5-plus-2026-02-15", "qwen3.5-plus-2026-04-20", "qwen3.5-397b-a17b") +
        alibaba(
            "2027-03-01",
            "qwen-max", "qwen-plus", "qwen-plus-latest", "qwen-plus-2025-01-25", "qwen-plus-2025-04-28", "qwen-plus-2025-07-14",
            "qwen-plus-2025-12-01", "qwen-flash", "qwen-flash-2025-07-28", "qwen-long", "qwen-coder-plus-1106", "qwen3-coder-flash",
            "qwen3-coder-flash-2025-07-28", "qwen3-vl-plus", "qwen3-vl-plus-us", "qwen3-vl-plus-2025-12-19-us", "qwen3-omni-flash",
            "qwen3.5-122b-a10b", "qwen3.5-27b", "qwen3.5-35b-a3b", "qwen3.5-flash", "qwen3.5-flash-2026-02-23", "qwen-14b-diandian",
            "glm-5", "kimi-k2.5", "MiniMax-M2.5", "baichuan2-turbo", "deepseek-r1-distill-llama-70b", "deepseek-r1-distill-llama-8b",
            "deepseek-r1-distill-qwen-1.5b", "llama-4-maverick-17b-128e-instruct", "llama-4-scout-17b-16e-instruct",
        )

    private val ROWS: Map<String, List<ModelRetirement>> = (OPENAI + OPENAI_SPEECH + ANTHROPIC + MOONSHOT + ALIBABA).groupBy({ it.first }, { it.second })

    /** [model]'s retirement on a provider of [format] at [baseUrl], whatever the date; null when none is listed there. */
    fun find(format: ApiFormat, baseUrl: String, model: String): ModelRetirement? =
        ROWS[model.trim().lowercase()]?.firstOrNull { it.maker.serves(format, baseUrl) }

    /** [find]'s retirement as it stands at [now]: before or after, and whether it is within [NOTICE] or past. */
    fun status(format: ApiFormat, baseUrl: String, model: String, now: Instant): RetirementStatus? {
        val r = find(format, baseUrl, model) ?: return null
        val after = !now.isBefore(r.offAt)
        return RetirementStatus(r, if (after) RetirementPhase.AFTER else RetirementPhase.BEFORE, warn = after || !now.isBefore(r.offAt.minus(NOTICE)))
    }

    /** [status] for [provider]'s [model] (its default when null). */
    fun status(provider: ProviderConfig, now: Instant, model: String? = null): RetirementStatus? =
        status(provider.format, provider.baseUrl, model ?: provider.model, now)
}
