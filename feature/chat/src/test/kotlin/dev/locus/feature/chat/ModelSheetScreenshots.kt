package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.repository.ModelList
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ProviderConfig
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.Variant
import dev.locus.feature.chat.agents.AgentRow
import org.junit.Test

/**
 * The redesigned model sheet (docs/design/model-picker.md): the pinned current model with its thinking chip, one-line
 * rows, Models | Coding agents, a long press's details, and its empty states.
 */
class ModelSheetScreenshots : ScreenshotTest() {
    private fun spec(id: String) = AgentCatalog.find(id, emptyList())!!

    private val agents = AgentPickerData(
        agents = listOf(
            AgentRow(spec("claude-acp"), AgentPhoneStatus.READY),
            AgentRow(spec("codex-acp"), AgentPhoneStatus.NEEDS_SIGN_IN),
            AgentRow(spec("opencode"), AgentPhoneStatus.NOT_INSTALLED),
            AgentRow(spec("antigravity-acp"), AgentPhoneStatus.DESKTOP_ONLY),
        ),
    )

    /** Two favourites, three recents (one a favourite, one the chat's model), and a provider that lists a model only a proxy names alike. */
    private val settings = Fx.settings.copy(
        picker = Fx.picker.copy(
            lists = Fx.lists + (
                "r" to ModelList.Loaded(
                    listOf(
                        RemoteModel("anthropic/claude-sonnet-5-5", "Claude Sonnet 5.5", contextWindow = 1_000_000, tools = true),
                        RemoteModel("google/gemini-3-pro", "Google: Gemini 3 Pro", contextWindow = 1_048_576, tools = true, vision = true),
                        RemoteModel("openai/gpt-5", "OpenAI: GPT-5", contextWindow = 400_000, tools = true),
                        RemoteModel("acme/tiny-3b", "Acme: Tiny 3B", contextWindow = 8_192, tools = false, vision = false),
                    ),
                )
                ),
            favorites = listOf(ModelRef("r", "google/gemini-3-pro"), ModelRef("a", "claude-haiku-5")),
            recents = listOf(ModelRef("a", "claude-opus-5-5"), ModelRef("a", "claude-haiku-5"), ModelRef("r", "anthropic/claude-sonnet-5-5"), ModelRef("r", "acme/tiny-3b")),
            defaultProviderId = "a",
        ),
    )

    @Composable
    private fun sheet(s: ComposerSettings, data: AgentPickerData? = null, first: Boolean = false) = ModelSheet(
        s.copy(agents = data), onPick = { _, _ -> }, onOpen = {}, onToggleFavorite = {}, onDismiss = {},
        agents = data, agentActions = data?.let { AgentPickActions() }, onAgent = data?.let { { _, _ -> } }, agentsFirst = first,
        onEffort = {}, onMakeDefault = {},
    )

    /** A chat: Claude Opus 5.5 pinned with its thinking chip, favourites, recents without repeats, then the providers. */
    @Test
    fun chat() = snap("sheet-model-redesign-chat", heightDp = 1700) { sheet(settings, agents) }

    /** Home: the pick is for the chat the next message starts; no cache note. */
    @Test
    fun home() = snap("sheet-model-redesign-home", heightDp = 1500) {
        sheet(settings.copy(home = true), agents.copy(home = true))
    }

    /** Home with Claude Code picked: the agent is pinned and the sheet opens on Coding agents. */
    @Test
    fun homeAgent() = snap("sheet-model-redesign-home-agent", heightDp = 1300, variants = listOf(Variant.Light360, Variant.Dark360)) {
        sheet(settings.copy(home = true), agents.copy(home = true, chosen = "claude-acp"))
    }

    /** A search that matches nothing in either tab. */
    @Test
    fun emptySearch() = snapAfter("sheet-model-redesign-empty-search", listOf(Step.Type("nothing like this")), heightDp = 900) { sheet(settings, agents) }

    /** A search that matches only an agent: the Models tab says so and offers the agent's tab. */
    @Test
    fun searchOtherTab() = snapAfter(
        "sheet-model-redesign-search-agent", listOf(Step.Type("codex")), heightDp = 900, variants = listOf(Variant.Light360, Variant.Dark360),
    ) { sheet(settings, agents) }

    /** No provider yet: nothing to pick, and the way to add one. */
    @Test
    fun noProviders() = snap("sheet-model-redesign-no-providers", heightDp = 1000) {
        sheet(ComposerSettings())
    }

    /** A model's details, from its row's long press: the raw id and what's known of it. */
    @Test
    fun details() = snap("sheet-model-redesign-details", heightDp = 900) {
        val row = currentPickerRow(Fx.anthropic, Fx.lists, Fx.controls, emptyList())!!
        ModelDetailsSheet(row, catalogOn = false, onDismiss = {})
    }

    /** An on-device model's details: its file, and a window but abilities partly unknown. */
    @Test
    fun detailsOnDevice() = snap("sheet-model-redesign-details-ondevice", heightDp = 900, variants = listOf(Variant.Light360, Variant.Dark360)) {
        val phone = chatProvider(ProviderConfig("p", "On this phone", ApiFormat.ON_DEVICE, "", "gguf:qwen3.5-0.8b-q4_k_m", requiresKey = false))
        val list = ModelList.Loaded(listOf(RemoteModel("gguf:qwen3.5-0.8b-q4_k_m", "Qwen3.5 0.8B", contextWindow = 16_384, tools = false, detail = "Q4_K_M · 0.5 GB · llama.cpp")))
        val row = currentPickerRow(phone, mapOf("p" to list), ChatControls(model = "gguf:qwen3.5-0.8b-q4_k_m"), emptyList())!!
        ModelDetailsSheet(row, catalogOn = true, onDismiss = {})
    }
}
