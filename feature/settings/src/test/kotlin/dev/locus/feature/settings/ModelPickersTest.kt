package dev.locus.feature.settings

import dev.locus.core.designsystem.Tone
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The backup and helper model pickers (#670), the editor's window after a model change, and the save check's tone. */
class ModelPickersTest {
    private val base = listOf(RemoteModel("gpt-4o-2024-11-20"), RemoteModel("gpt-4.1"))

    private fun load(provider: ProviderConfig): Pair<List<String>, Boolean> {
        var asked = false
        var ids = emptyList<String>()
        loadPickerModels(provider, { _, _, done -> asked = true; done(Result.success(base)) }) { ids = it.getOrThrow().map(RemoteModel::id) }
        return ids to asked
    }

    @Test
    fun `an Azure OpenAI provider offers only its saved deployment, and its list isn't asked`() {
        val azure = ProviderConfig("az", "Azure OpenAI", ApiFormat.OPENAI_CHAT, "https://my-res.openai.azure.com/openai/v1", "prod-chat")
        assertEquals(listOf("prod-chat") to false, load(azure))
        // Other providers, another Azure-host address included, list theirs.
        val foundry = ProviderConfig("f", "Foundry", ApiFormat.OPENAI_CHAT, "https://my-res.services.ai.azure.com/models", "m")
        assertEquals(listOf("gpt-4o-2024-11-20", "gpt-4.1") to true, load(foundry))
        assertTrue(load(ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_CHAT, "https://api.openai.com/v1", "gpt")).second)
    }

    @Test
    fun `typing another model id clears the window, picking one with a window sets it`() {
        assertEquals("", windowAfterModel("200000", oldModel = "gpt-a", newModel = "gpt-b", listed = null))
        assertEquals("128000", windowAfterModel("200000", oldModel = "gpt-a", newModel = "gpt-b", listed = 128_000))
        assertEquals("200000", windowAfterModel("200000", oldModel = "gpt-a", newModel = "gpt-a", listed = null))
    }

    @Test
    fun `a provider saved without a check is said in the caution tone`() {
        assertEquals(Tone.Caution, ProviderCheck.NotChecked.tone)
        assertEquals(Tone.Neutral, ProviderCheck.Works(3).tone)
        assertEquals(Tone.Neutral, ProviderCheck.Saved.tone)
        assertEquals(Tone.Critical, ProviderCheck.KeyRejected.tone)
        assertEquals(Tone.Critical, ProviderCheck.Unreachable.tone)
    }
}
