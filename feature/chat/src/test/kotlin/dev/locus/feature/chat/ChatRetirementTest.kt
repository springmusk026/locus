package dev.locus.feature.chat

import dev.locus.core.data.repository.RetirementNotices
import dev.locus.core.designsystem.RetirementLabel
import dev.locus.core.llm.CatalogModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RetirementPhase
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
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The chat's banner for a retiring or switched-off model (#781): when it shows, and that only a tap changes the model. */
class ChatRetirementTest {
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

    private val openAi = ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-4o")
    private val settings = AppSettings(providers = listOf(openAi), defaultProviderId = "o", autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false)

    private fun at(text: String) = Instant.parse(text)

    @Test
    fun `the banner shows from sixty days before the day, and after it`() {
        val name = { id: String -> id }
        assertNull(chatRetirementNotice("c", openAi, "gpt-4o", at("2026-11-14T23:59:59Z"), emptySet(), name))
        val soon = assertNotNull(chatRetirementNotice("c", openAi, "gpt-4o", at("2026-11-15T00:00:00Z"), emptySet(), name))
        assertEquals(RetirementPhase.BEFORE, soon.status.phase)
        assertEquals("gpt-6-luna", soon.replacement)
        assertEquals("o", soon.providerId)
        val off = assertNotNull(chatRetirementNotice("c", openAi, "gpt-4o", at("2027-01-14T00:00:00Z"), emptySet(), name))
        assertEquals(RetirementPhase.AFTER, off.status.phase)
        // Another model, another host: nothing.
        assertNull(chatRetirementNotice("c", openAi, "gpt-6-luna", at("2027-01-14T00:00:00Z"), emptySet(), name))
        assertNull(chatRetirementNotice("c", openAi.copy(baseUrl = "https://openrouter.ai/api/v1"), "gpt-4o", at("2027-01-14T00:00:00Z"), emptySet(), name))
    }

    @Test
    fun `a model without a replacement has a banner that names none`() {
        val qwen = ProviderConfig("q", "Qwen", ApiFormat.OPENAI_CHAT, "https://dashscope-intl.aliyuncs.com/compatible-mode/v1", "qwen3.5-plus")
        val notice = assertNotNull(chatRetirementNotice("c", qwen, "qwen3.5-plus", at("2026-12-25T00:00:00Z"), emptySet()) { it })
        assertNull(notice.replacement)
        assertNull(notice.replacementName)
        // Sixty days before the first of March is the thirty-first of December.
        assertNull(chatRetirementNotice("c", qwen, "qwen-plus", at("2026-12-30T23:59:59Z"), emptySet()) { it })
        assertNotNull(chatRetirementNotice("c", qwen, "qwen-plus", at("2026-12-31T00:00:00Z"), emptySet()) { it })
    }

    @Test
    fun `a dismissal holds for that chat and phase only`() {
        val name = { id: String -> id }
        val dismissed = setOf(RetirementNotices.key("c", "gpt-4o", RetirementPhase.BEFORE))
        assertNull(chatRetirementNotice("c", openAi, "gpt-4o", at("2027-01-01T00:00:00Z"), dismissed, name))
        assertNotNull(chatRetirementNotice("other", openAi, "gpt-4o", at("2027-01-01T00:00:00Z"), dismissed, name))
        // Switched off: the banner comes back once.
        assertNotNull(chatRetirementNotice("c", openAi, "gpt-4o", at("2027-01-14T00:00:00Z"), dismissed, name))
    }

    @Test
    fun `model sheet rows carry the label, and the catalogue's deprecated flag alone says being retired`() {
        val p = chatProvider(openAi)
        val controls = ChatControls(model = "gpt-4o")
        val now = at("2027-01-01T00:00:00Z")
        val catalog = { _: ChatProvider, id: String -> if (id == "gpt-4-turbo") CatalogModel(deprecated = true) else null }
        val rows = buildModelPicker(listOf(p), emptyMap(), "o", controls, emptyList(), emptyList(), catalog = catalog, yours = mapOf("o" to dev.locus.core.model.PickerChoice(all = false, chosen = listOf("gpt-4-turbo"))), now = now)
            .flatMap { it.rows }
        assertEquals(RetirementLabel.Retiring(LocalDate.parse("2027-01-14")), rows.first { it.id == "gpt-4o" }.retirement)
        assertEquals(RetirementLabel.BeingRetired, rows.first { it.id == "gpt-4-turbo" }.retirement)
        val pinned = assertNotNull(currentPickerRow(p, emptyMap(), controls, emptyList(), now = at("2027-01-14T00:00:00Z")))
        assertEquals(RetirementLabel.SwitchedOff, pinned.retirement)
        // Without a time, as before: no labels.
        assertNull(currentPickerRow(p, emptyMap(), controls, emptyList())?.retirement)
    }

    private suspend fun TestScope.chat(now: String): Triple<TestGraph, String, ChatViewModel> {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val chat = g.conversations.create("o").id
        val notices = RetirementNotices(null) { at(now).toEpochMilli() }
        val vm = host.add(
            ChatViewModel(
                chat, g.conversations, g.settingsRepository, g.directory, g.runner, g.browser, g.workspaceRepository, g.library, g.workspace, g.onDevice,
                g.sentRequests, g.sideQuestions, g.changes, g.compute, g.receipts, retirementNotices = notices,
            ),
        )
        backgroundScope.launch { vm.uiState.collect {} }
        backgroundScope.launch { vm.retirementNotice.collect {} }
        runCurrent()
        return Triple(g, chat, vm)
    }

    @Test
    fun `the banner changes nothing until Switch is tapped, before and after the day`() = runTest {
        for (now in listOf("2026-12-22T00:00:00Z", "2027-01-14T00:00:00Z")) {
            val (g, chat, vm) = chat(now)
            val notice = assertNotNull(vm.retirementNotice.first { it != null }, now)
            assertEquals("GPT-6 Luna", notice.replacementName)
            runCurrent()
            // Shown, and nothing moved: the chat and the provider are as they were.
            assertNull(g.conversations.get(chat)?.modelOverride, now)
            assertEquals("gpt-4o", g.settingsRepository.current().providers.single().model, now)
            assertEquals("gpt-4o", vm.uiState.first { !it.loading }.controls.model, now)

            vm.switchRetiredModel(notice)
            runCurrent()
            assertEquals("gpt-6-luna", g.conversations.get(chat)?.modelOverride, now)
            assertEquals("gpt-4o", g.settingsRepository.current().providers.single().model, now)
            assertNull(vm.retirementNotice.first { it == null }, now)
        }
    }

    @Test
    fun `a tap on a banner drawn before the model was changed by hand leaves the new choice`() = runTest {
        val (g, chat, vm) = chat("2027-01-14T00:00:00Z")
        val stale = assertNotNull(vm.retirementNotice.first { it != null })
        vm.setModel("o", "gpt-6.2-sol")
        runCurrent()
        vm.switchRetiredModel(stale)
        runCurrent()
        assertEquals("gpt-6.2-sol", g.conversations.get(chat)?.modelOverride)
    }

    @Test
    fun `a run's own banner comes first`() {
        val run = dev.locus.core.data.agent.RunState()
        fun shown(r: dev.locus.core.data.agent.RunState) = runBannerShown(ChatUiState(loading = false, run = r))
        assertEquals(false, shown(run))
        assertEquals(true, shown(run.copy(error = "OpenAI had an internal error (HTTP 500).")))
        assertEquals(true, shown(run.copy(notice = "Stopped")))
        assertEquals(true, shown(run.copy(interrupted = true)))
        assertEquals(false, shown(run.copy(interrupted = true, running = true)))
    }

    @Test
    fun `dismiss hides the banner without changing the model`() = runTest {
        val (g, chat, vm) = chat("2026-12-22T00:00:00Z")
        val notice = assertNotNull(vm.retirementNotice.first { it != null })
        vm.dismissRetirement(notice)
        runCurrent()
        assertNull(vm.retirementNotice.first { it == null })
        assertNull(g.conversations.get(chat)?.modelOverride)
        // The sheet still labels the row.
        assertEquals(at("2026-12-22T00:00:00Z"), vm.uiState.first { !it.loading }.picker.retirementsAt)
    }
}
