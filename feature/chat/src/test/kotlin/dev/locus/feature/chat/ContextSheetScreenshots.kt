package dev.locus.feature.chat

import dev.locus.core.agent.ContextBreakdown
import dev.locus.core.agent.ContextBreakdown.Section
import dev.locus.core.agent.ContextBreakdown.Share
import dev.locus.core.data.acp.AcpCommand
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalUsage
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import dev.locus.feature.chat.agents.ExternalChatActions
import dev.locus.feature.chat.agents.ExternalChatHeader
import dev.locus.feature.chat.agents.ExternalChatScreen
import dev.locus.feature.chat.agents.NoUsageSheet
import dev.locus.feature.chat.agents.UsageSheet
import org.junit.Test

/** The context sheet and `/context` (docs/design/saved-prompts.md, "Built-in commands"): each state, from plain data. */
class ContextSheetScreenshots : ScreenshotTest() {
    private val variants = listOf(Variant.Light360, Variant.Dark360, Variant.Font200)
    private val actions = ContextSheetActions(onCompact = {})

    /** A chat twelve requests in, the last one 48K of a 200K window, mostly read from the cache. */
    private val tokens = ChatTokens(
        context = 48_640,
        window = 200_000,
        requests = 12,
        totalInput = 402_118,
        totalOutput = 9_734,
        totalCached = 351_020,
        totalCacheWritten = 41_907,
        recentSteps = listOf(StepCache(11, 46_102, 44_870, 1_232, 0), StepCache(12, 48_211, 46_102, 2_109, 0)),
    )

    /** The provider's 48,211 split by part; the parts sum to it, as [ContextBreakdown.of] scales them. */
    private val reported = ContextBreakdown(
        sections = listOf(
            Share(Section.SYSTEM, 6_204),
            Share(Section.TOOLS, 14_877),
            Share(Section.MEMORY, 1_312),
            Share(Section.SKILLS, 488),
            Share(Section.PROJECT, 902),
            Share(Section.INSTRUCTIONS, 341),
            Share(Section.HISTORY, 9_655),
            Share(Section.TOOL_RESULTS, 14_432),
        ),
        total = 48_211,
        reported = true,
        cached = 46_102,
        window = 200_000,
        deferredTools = 23,
    )

    @Test
    fun nothingSent() = snap("sheet-context-nothing-sent", heightDp = 600, variants = variants) {
        ContextSheet(ChatTokens(window = 200_000), Fx.anthropic, BreakdownState.NothingSent, ContextSheetActions())
    }

    @Test
    fun notKept() = snap("sheet-context-not-kept", heightDp = 1300, variants = variants) {
        ContextSheet(tokens, Fx.anthropic, BreakdownState.NotKept, actions)
    }

    @Test
    fun providerCounts() = snap("sheet-context-reported", heightDp = 2000, variants = variants) {
        ContextSheet(tokens, Fx.anthropic, BreakdownState.Ready(reported), actions)
    }

    /** A local server that reports no usage: the header's meter is hidden, the sheet is all estimate. */
    @Test
    fun estimateOnly() = snap("sheet-context-estimate", heightDp = 1600, variants = variants) {
        val estimate = ContextBreakdown(
            sections = listOf(Share(Section.SYSTEM, 5_980), Share(Section.TOOLS, 9_120), Share(Section.MEMORY, 640), Share(Section.HISTORY, 3_310), Share(Section.TOOL_RESULTS, 2_204)),
            total = 21_254,
            reported = false,
            window = 128_000,
        )
        val provider = chatProvider(ProviderConfig("l", "LM Studio", ApiFormat.OPENAI_CHAT, "http://192.168.1.20:1234/v1", "qwen3.6-27b"))
        ContextSheet(ChatTokens(window = 128_000), provider, BreakdownState.Ready(estimate), ContextSheetActions())
    }

    @Test
    fun noWindow() = snap("sheet-context-no-window", heightDp = 2000, variants = variants) {
        val provider = chatProvider(ProviderConfig("r", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "acme/new-model"))
        ContextSheet(tokens.copy(window = null), provider, BreakdownState.Ready(reported.copy(window = null, deferredTools = 0)), actions)
    }

    /** A GGUF model on the phone: llama.cpp's own count, most of it reused from the last turn's KV cache. */
    @Test
    fun onDevice() = snap("sheet-context-on-device", heightDp = 1700, variants = variants) {
        val provider = chatProvider(ProviderConfig("d", "On this phone", ApiFormat.ON_DEVICE, "", "gguf:qwen3.5-4b-q4_k_m"))
        val gguf = ContextBreakdown(
            sections = listOf(Share(Section.SYSTEM, 2_150), Share(Section.TOOLS, 1_402), Share(Section.MEMORY, 210), Share(Section.HISTORY, 1_874), Share(Section.TOOL_RESULTS, 611)),
            total = 6_247,
            reported = true,
            cached = 5_380,
            window = 16_384,
            onDevice = true,
        )
        val chat = ChatTokens(context = 6_512, window = 16_384, requests = 4, totalInput = 19_210, totalOutput = 1_093, totalCached = 14_602)
        ContextSheet(chat, provider, BreakdownState.Ready(gguf), actions)
    }

    // A coding agent's chat: Locus has no request there, so `/context` shows what the agent reports.

    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }

    @Test
    fun externalReported() = snap("sheet-context-external", heightDp = 900, variants = variants) {
        UsageSheet("Claude Code", ExternalUsage(used = 53_000, size = 200_000, cost = 0.42, currency = "USD"), onDismiss = {}, noSplit = true)
    }

    @Test
    fun externalNothingReported() = snap("sheet-context-external-none", heightDp = 500, variants = variants) {
        NoUsageSheet("Claude Code", onDismiss = {})
    }

    /** `/con` in an agent chat whose agent has no `context` command of its own: Locus's row, after the agent's matches. */
    @Test
    fun externalSlash() = snap("external-slash-context", variants = variants) {
        val header = ExternalChatHeader("Port the API routes to Hono", claude, ExternalWhere.Phone("projects/garden-app"))
        val commands = listOf(AcpCommand("compact", "Summarise the conversation"), AcpCommand("review", "Review the current changes"))
        ExternalChatScreen(header, true, ExternalChatState(phase = ExternalPhase.Ready, commands = commands), emptyMap(), null, ExternalChatActions(), initialText = "/co")
    }
}
