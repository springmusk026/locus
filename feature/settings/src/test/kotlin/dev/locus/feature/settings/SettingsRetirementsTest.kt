package dev.locus.feature.settings

import dev.locus.core.data.repository.RetirementNotices
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RetirementPhase
import dev.locus.core.data.store.StoreBuild
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Settings' warnings for retiring models (docs/design/model-retirements.md), with the clock on either side of
 * GPT-4o's day on OpenAI's API (2027-01-14): each saved choice is warned about and only changes on the Switch tap.
 */
class SettingsRetirementsTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        try {
            body()
        } finally {
            host.clear()
        }
    }

    private val before = Instant.parse("2027-01-10T12:00:00Z")
    private val after = Instant.parse("2027-01-20T12:00:00Z")
    private val openAi = ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-4o", contextWindow = 128_000)
    private val current = openAi.copy(id = "n", name = "OpenAI new", model = "gpt-6-luna", contextWindow = null)
    private val openRouter = ProviderConfig("r", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "gpt-4o")

    private class Fixture(val graph: TestGraph, val vm: SettingsViewModel)

    private fun TestScope.fixture(settings: AppSettings, now: Instant): Fixture {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val vm = host.add(
            SettingsViewModel(
                g.settingsRepository, g.tools, g.ssh, g.onDeviceModels, g.onDevice, g.ggufModels, g.chatGpt, g.telegram, g.email, g.reachMe,
                g.mcpPreference, g.io, g.directory, g.conversations, StoreBuild(), RetirementNotices(null) { now.toEpochMilli() },
            ),
        )
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        return Fixture(g, vm)
    }

    private suspend fun Fixture.state() = vm.uiState.first { !it.loading }

    private suspend fun Fixture.stored() = graph.settingsRepository.current()

    @Test
    fun `a provider's retiring default is warned about before and after the day, and only the Switch moves it`() {
        for ((now, phase) in listOf(before to RetirementPhase.BEFORE, after to RetirementPhase.AFTER)) runTest {
            val settings = AppSettings(providers = listOf(openAi, current), defaultProviderId = "o")
            val f = fixture(settings, now)
            val notice = f.state().retirements.defaults.single()
            assertEquals("o", notice.provider.id)
            assertEquals(ModelSlot.Default, notice.slot)
            assertEquals(phase, notice.status.phase)
            assertEquals("gpt-6-luna", notice.replacement)
            // Shown, not applied.
            assertEquals(settings.providers, f.stored().providers)

            f.vm.switchRetiredModel(notice).join()
            val saved = f.stored().providers.first { it.id == "o" }
            assertEquals("gpt-6-luna", saved.model)
            // The window was the old model's, as when another id is typed in the editor.
            assertNull(saved.contextWindow)
            assertEquals(openAi.copy(model = "gpt-6-luna", contextWindow = null), saved)
            assertEquals(current, f.stored().providers.first { it.id == "n" })
            assertTrue(f.vm.uiState.first { !it.loading && it.retirements.defaults.isEmpty() }.retirements.defaults.isEmpty())
        }
    }

    @Test
    fun `a helper model chosen by hand is warned about before and after the day, and only the Switch moves it`() {
        for ((now, phase) in listOf(before to RetirementPhase.BEFORE, after to RetirementPhase.AFTER)) runTest {
            val settings = AppSettings(providers = listOf(current), helperProviderId = "n", helperModel = "gpt-4o")
            val f = fixture(settings, now)
            val notice = assertNotNull(f.state().retirements.helper)
            assertEquals(ModelSlot.Helper, notice.slot)
            assertEquals(phase, notice.status.phase)
            assertTrue(f.state().retirements.defaults.isEmpty())
            assertEquals("gpt-4o", f.stored().helperModel)

            f.vm.switchRetiredModel(notice).join()
            assertEquals("n", f.stored().helperProviderId)
            assertEquals("gpt-6-luna", f.stored().helperModel)
            assertEquals(listOf(current), f.stored().providers)
        }
    }

    @Test
    fun `without a replacement every choice is warned about and none is changed`() = runTest {
        val qwen = ProviderConfig("q", "Qwen", ApiFormat.OPENAI_CHAT, "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus", contextWindow = 128_000)
        val settings = AppSettings(providers = listOf(qwen), defaultProviderId = "q", helperProviderId = "q", helperModel = "qwen-flash", fallbackModels = listOf(ModelRef("q", "glm-5")))
        val f = fixture(settings, after)
        val all = f.state().retirements.let { it.defaults + listOfNotNull(it.helper) + it.backups }
        assertEquals(listOf("qwen-plus", "qwen-flash", "glm-5"), all.map { it.model })
        for (notice in all) {
            assertNull(notice.replacement)
            f.vm.switchRetiredModel(notice).join()
        }
        val stored = f.stored()
        assertEquals(listOf(qwen), stored.providers)
        assertEquals("qwen-flash", stored.helperModel)
        assertEquals(settings.fallbackModels, stored.fallbackModels)
    }

    @Test
    fun `a helper on the provider's own retiring default is warned about too, and an automatic one isn't`() = runTest {
        val chosen = fixture(AppSettings(providers = listOf(openAi), helperProviderId = "o"), before).state().retirements
        assertEquals("gpt-4o", assertNotNull(chosen.helper).model)
        assertNull(fixture(AppSettings(providers = listOf(openAi), helperAutomatic = true), before).state().retirements.helper)
    }

    @Test
    fun `a retiring backup model is warned about before and after the day, and the Switch replaces it in place`() {
        for ((now, phase) in listOf(before to RetirementPhase.BEFORE, after to RetirementPhase.AFTER)) runTest {
            val chain = listOf(ModelRef("n", "gpt-6.2-sol"), ModelRef("n", "gpt-4.1"), ModelRef("n", "gpt-6.1-terra"))
            val f = fixture(AppSettings(providers = listOf(current), fallbackModels = chain), now)
            val notice = f.state().retirements.backups.single()
            assertEquals(ModelSlot.Backup(1), notice.slot)
            assertEquals(phase, notice.status.phase)
            assertEquals(chain, f.stored().fallbackModels)

            f.vm.switchRetiredModel(notice).join()
            assertEquals(listOf(ModelRef("n", "gpt-6.2-sol"), ModelRef("n", "gpt-6-luna"), ModelRef("n", "gpt-6.1-terra")), f.stored().fallbackModels)
        }
    }

    @Test
    fun `a backup moved to a replacement already in the chain isn't kept twice`() = runTest {
        val chain = listOf(ModelRef("n", "gpt-4o-mini"), ModelRef("n", "gpt-6.2-sol"), ModelRef("n", "gpt-6-luna"))
        val f = fixture(AppSettings(providers = listOf(current), fallbackModels = chain), after)
        f.vm.switchRetiredModel(f.state().retirements.backups.single()).join()
        assertEquals(listOf(ModelRef("n", "gpt-6-luna"), ModelRef("n", "gpt-6.2-sol")), f.stored().fallbackModels)
    }

    @Test
    fun `a Switch for a setting changed since the warning changes nothing`() = runTest {
        val f = fixture(AppSettings(providers = listOf(openAi), helperProviderId = "o", fallbackModels = listOf(ModelRef("o", "gpt-4.1"))), before)
        val s = f.state().retirements
        val edited = openAi.copy(model = "gpt-6.2-sol")
        f.graph.settingsRepository.saveProvider(edited, null)
        f.graph.settingsRepository.setFallbackModels(listOf(ModelRef("o", "gpt-6.1-terra")))
        val stored = f.stored()

        listOfNotNull(s.defaults.single(), s.helper, s.backups.single()).forEach { f.vm.switchRetiredModel(it).join() }
        assertEquals(stored, f.stored())
    }

    @Test
    fun `models on a host that isn't the maker's own API get no warning`() = runTest {
        val settings = AppSettings(providers = listOf(openRouter), helperProviderId = "r", fallbackModels = listOf(ModelRef("r", "gpt-4.1")))
        for (now in listOf(before, after)) {
            assertEquals(SettingsRetirements(), fixture(settings, now).state().retirements)
        }
    }

    @Test
    fun `the pure check sees the same as the view model, and nothing for a model that isn't retiring`() {
        val settings = AppSettings(providers = listOf(openAi, current), helperProviderId = "n", fallbackModels = listOf(ModelRef("n", "")))
        val r = settingsRetirements(settings, before)
        assertEquals(listOf("o"), r.defaults.map { it.provider.id })
        assertNull(r.helper)
        assertTrue(r.backups.isEmpty())
        // Before the notice period too: Settings warns whenever a saved model has a day, near or not.
        assertEquals(1, settingsRetirements(settings, Instant.parse("2026-06-01T00:00:00Z")).defaults.size)
    }
}
