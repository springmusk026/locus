package dev.locus.feature.chat

import dev.locus.core.data.repository.ModelList
import dev.locus.core.llm.CatalogModel
import dev.locus.core.llm.CatalogProvider
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelNames
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ProviderConfig
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The model pill's name: the model sheet's, never the "gguf" of an on-device model's id nor a raw hosted id. */
class ComposerModelNameTest {
    private val phone = chatProvider(ProviderConfig("p", "On this phone", ApiFormat.ON_DEVICE, "", "gguf:qwen3.5-0.8b-q4_k_m", requiresKey = false))
    private val anthropic = chatProvider(ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5"))
    private val openAi = chatProvider(ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5.2"))
    private val lists = mapOf(
        "p" to ModelList.Loaded(
            listOf(
                RemoteModel("gguf:qwen3.5-0.8b-q4_k_m", "Qwen3.5 0.8B", detail = "Q4_K_M · 0.5 GB · llama.cpp"),
                RemoteModel("gguf:gemma-3-1b-it-q8_0", "Gemma 3 1B", detail = "Q8_0 · 1.1 GB · llama.cpp"),
            ),
        ),
        "a" to ModelList.Loaded(listOf(RemoteModel("claude-opus-5-5", "Claude Opus 5.5"), RemoteModel("claude-haiku-5", "claude-haiku-5"))),
    )
    private val catalog = ModelCatalogIndex(
        mapOf(
            "openai" to CatalogProvider("https://api.openai.com/v1", mapOf("gpt-5.2" to CatalogModel(name = "GPT-5.2"), "o3-mini" to CatalogModel(name = "o3-mini"))),
            "anthropic" to CatalogProvider(models = mapOf("claude-haiku-5" to CatalogModel(name = "Claude Haiku 5"))),
        ),
    )

    @Test
    fun `an on-device model takes the name the model sheet gives it`() {
        assertEquals("Gemma 3 1B", modelDisplayName(phone, "gguf:gemma-3-1b-it-q8_0", lists))
        assertEquals("Qwen3.5 0.8B", modelDisplayName(phone, "gguf:qwen3.5-0.8b-q4_k_m", lists))
        // Not in the list (yet): null, and the pill falls back to the id's tidied name.
        assertNull(modelDisplayName(phone, "gguf:other-q4_k_m", lists))
        assertNull(modelDisplayName(phone, "gguf:qwen3.5-0.8b-q4_k_m", mapOf("p" to ModelList.Loading)))
        assertNull(modelDisplayName(phone, "", lists))
        assertNull(modelDisplayName(null, "gguf:qwen3.5-0.8b-q4_k_m", lists))
    }

    @Test
    fun `a hosted model takes the listed name, then the catalogue's`() {
        assertEquals("Claude Opus 5.5", modelDisplayName(anthropic, "claude-opus-5-5", lists))
        // The list only repeats the id: the catalogue names it.
        assertEquals("Claude Haiku 5", modelDisplayName(anthropic, "claude-haiku-5", lists, catalog))
        assertNull(modelDisplayName(anthropic, "claude-haiku-5", lists))
        assertEquals("GPT-5.2", modelDisplayName(openAi, "gpt-5.2", emptyMap(), catalog))
        assertNull(modelDisplayName(openAi, "gpt-9", emptyMap(), catalog))
    }

    @Test
    fun `the name matches the model sheet's row title`() {
        listOf(anthropic to "claude-opus-5-5", anthropic to "claude-haiku-5", openAi to "gpt-5.2", phone to "gguf:gemma-3-1b-it-q8_0").forEach { (p, id) ->
            val row = currentPickerRow(p, lists, ChatControls(model = id), emptyList()) { cp, m -> catalog.lookup(cp.baseUrl, cp.format, m) }!!
            assertEquals(row.title, modelDisplayName(p, id, lists, catalog))
            assertEquals(row.title, composerModelName(ChatControls(model = id, modelName = modelDisplayName(p, id, lists, catalog)), p))
        }
    }

    @Test
    fun `a model with no listed name is titled as the pill names it`() {
        listOf(anthropic to "claude-sonnet-5-5-20260301", anthropic to "anthropic/claude-opus-4-1", openAi to "openai/gpt-oss-120b").forEach { (p, id) ->
            val row = currentPickerRow(p, lists, ChatControls(model = id), emptyList())!!
            val name = modelDisplayName(p, id, lists)
            assertNull(name)
            assertEquals(row.title, composerModelName(ChatControls(model = id, modelName = name), p))
            assertEquals(ModelNames.display(id), row.title)
        }
        // A list that only repeats the short id (without its vendor) is no name either.
        val repeated = mapOf("o" to ModelList.Loaded(listOf(RemoteModel("openai/gpt-oss-120b", "gpt-oss-120b"))))
        assertNull(modelDisplayName(openAi, "openai/gpt-oss-120b", repeated))
        assertEquals("GPT OSS 120B", currentPickerRow(openAi, repeated, ChatControls(model = "openai/gpt-oss-120b"), emptyList())!!.title)
    }

    @Test
    fun `search still finds a model by its id, and titles stay unambiguous per provider`() {
        val providers = listOf(anthropic, openAi)
        val raw = mapOf("o" to ModelList.Loaded(listOf(RemoteModel("openai/gpt-oss-120b"))), "a" to ModelList.Loaded(listOf(RemoteModel("claude-opus-5-5"))))
        val sections = buildModelPicker(providers, raw, "o", ChatControls(model = "gpt-5.2"), emptyList(), emptyList(), query = "openai/gpt-oss")
        val found = sections.flatMap { it.rows }.filter { it.id == "openai/gpt-oss-120b" }
        assertEquals(listOf("GPT OSS 120B"), found.map { it.title })
        assertEquals(emptySet(), ambiguousTitles(found))
        val twice = found + found.map { it.copy(ref = ModelRef("a", it.id)) }
        assertEquals(setOf("gpt oss 120b"), ambiguousTitles(twice))
    }

    @Test
    fun `an unnamed on-device model never falls back to its key`() {
        assertEquals("On this phone", composerModelName(ChatControls(model = "gguf:"), phone))
        assertEquals("On this phone", composerModelName(ChatControls(model = "gguf:", modelName = "  "), phone))
    }

    @Test
    fun `the pill uses the sheet's name, then the humanised id, then the provider`() {
        val gemma = ChatControls(model = "gguf:gemma-3-1b-it-q8_0", modelName = modelDisplayName(phone, "gguf:gemma-3-1b-it-q8_0", lists))
        assertEquals("Gemma 3 1B", composerModelName(gemma, phone))
        assertEquals("Qwen3.5 0.8B", composerModelName(ChatControls(model = "gguf:qwen3.5-0.8b-q4_k_m"), phone))
        assertEquals("Claude Opus 5.5", composerModelName(ChatControls(model = "claude-opus-5-5"), anthropic))
        assertEquals("Claude Opus 5.5", composerModelName(ChatControls(model = "claude-opus-5-5", modelName = "Claude Opus 5.5"), anthropic))
        assertEquals("GPT-5.2", composerModelName(ChatControls(model = "gpt-5.2"), openAi))
        assertEquals("Anthropic", composerModelName(ChatControls(model = ""), anthropic))
    }

    @Test
    fun `compare and plan-run titles name models alike`() {
        assertEquals("Claude Opus 5.5", compareTitle(ModelRef("a", "claude-opus-5-5"), lists))
        assertEquals("GPT-5.2", compareTitle(ModelRef("o", "gpt-5.2"), lists))
        assertEquals("Claude Haiku 5", compareTitle(ModelRef("a", "claude-haiku-5"), lists))
        assertEquals("GPT-5.2", modelLabel(ModelRef("o", "openai/gpt-5.2")))
    }

    @Test
    fun `the context sheet names the chat's model as the pill does`() {
        val controls = ChatControls(model = "claude-opus-5-5", modelName = "Claude Opus 5.5")
        assertEquals("Anthropic · ${composerModelName(controls, anthropic)}", contextSheetSubtitle(anthropic, controls))
        assertEquals("Anthropic · Claude Haiku 5", contextSheetSubtitle(anthropic, ChatControls(model = "claude-haiku-5", modelOverridden = true)))
        assertEquals("On this phone · Qwen3.5 0.8B", contextSheetSubtitle(phone, ChatControls(model = "gguf:qwen3.5-0.8b-q4_k_m")))
        // No model in the controls yet: the provider's own, humanised.
        assertEquals("OpenAI · GPT-5.2", contextSheetSubtitle(openAi, ChatControls()))
    }
}
