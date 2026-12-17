package dev.locus.core.data.repository

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ModelRefs
import dev.locus.core.model.ProviderConfig
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The model sheet's Recent (docs/design/model-picker.md): models messages were sent with, newest first. */
class RecentModelsTest {
    private val router = ProviderConfig("r", "Router", ApiFormat.OPENAI_CHAT, "https://router.test/v1", "openai/gpt-5", requiresKey = false)
    private val phone = ProviderConfig("p", "On this phone", ApiFormat.ON_DEVICE, "", "gemma-3n", requiresKey = false)

    @Test
    fun `a send records the chat's model, deduped and newest first, across providers`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(providers = listOf(router, phone), defaultProviderId = "r"))
        val a = g.conversations.create("r").id
        g.conversations.setModel(a, "r", "google/gemini-3-pro")
        val b = g.conversations.create("p").id
        g.settingsRepository.recordSentModel(g.conversations.get(a))
        g.settingsRepository.recordSentModel(g.conversations.get(b))
        g.settingsRepository.recordSentModel(g.conversations.get(a))
        assertEquals(listOf(ModelRef("r", "google/gemini-3-pro"), ModelRef("p", "gemma-3n")), g.settingsRepository.current().recentModels)
    }

    @Test
    fun `temporary chats leave nothing in Recent`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(providers = listOf(router), defaultProviderId = "r"))
        val temporary = g.conversations.create("r", temporary = true)
        g.settingsRepository.recordSentModel(temporary)
        assertTrue(g.settingsRepository.current().recentModels.isEmpty())
    }

    @Test
    fun `Recent keeps more than the sheet shows, so favourites and the chat's own model don't empty it`() {
        var recent = emptyList<ModelRef>()
        (1..12).forEach { recent = ModelRefs.pushRecent(recent, ModelRef("r", "m$it")) }
        assertEquals(10, recent.size)
        assertEquals(ModelRef("r", "m12"), recent.first())
    }

    @Test
    fun `removing a provider drops its recent and favourite models, deleting a file drops that model`() = runTest {
        val g = TestGraph(
            backgroundScope,
            AppSettings(
                providers = listOf(router, phone),
                recentModels = listOf(ModelRef("p", "gemma-3n"), ModelRef("r", "openai/gpt-5"), ModelRef("p", "qwen3-4b")),
                favoriteModels = listOf(ModelRef("r", "openai/gpt-5"), ModelRef("p", "qwen3-4b")),
            ),
        )
        g.settingsRepository.forgetOnDeviceModel("gemma-3n")
        assertEquals(listOf(ModelRef("r", "openai/gpt-5"), ModelRef("p", "qwen3-4b")), g.settingsRepository.current().recentModels)
        g.settingsRepository.deleteProvider("r")
        assertEquals(listOf(ModelRef("p", "qwen3-4b")), g.settingsRepository.current().recentModels)
        assertEquals(listOf(ModelRef("p", "qwen3-4b")), g.settingsRepository.current().favoriteModels)
    }
}
