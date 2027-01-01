package dev.locus.feature.settings

import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.data.store.StoreBuild
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Settings over the real repositories: providers and their keys, tool permissions, the reviewer, SSH. */
class SettingsViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    /** runTest that clears the view models at the end, before Main is reset. */
    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        try {
            body()
        } finally {
            host.clear()
        }
    }

    private val anthropic = ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.test", "claude")
    private val openAi = ProviderConfig("b", "OpenAI", ApiFormat.OPENAI_CHAT, "https://api.openai.test/v1", "gpt")

    private class Fixture(val graph: TestGraph, val vm: SettingsViewModel)

    private fun TestScope.fixture(settings: AppSettings = AppSettings(), store: StoreBuild = StoreBuild()): Fixture {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val vm = host.add(SettingsViewModel(g.settingsRepository, g.tools, g.ssh, g.onDeviceModels, g.onDevice, g.ggufModels, g.chatGpt, g.telegram, g.email, g.reachMe, g.mcpPreference, g.io, g.directory, g.conversations, store))
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        return Fixture(g, vm)
    }

    private suspend fun SettingsViewModel.state(until: (SettingsUiState) -> Boolean) = uiState.first { !it.loading && until(it) }

    @Test
    fun `a revoked remembered approval comes back as it was when the revoke is undone`() = runTest {
        val now = System.currentTimeMillis()
        val rule = dev.locus.core.model.RememberedApproval(
            id = "r1", tool = "run_command", kind = dev.locus.core.model.ApprovalScopeKind.COMMAND, value = "./gradlew test",
            createdAt = now, expiresAt = now + dev.locus.core.model.RememberedApproval.DEFAULT_TTL_MS,
        )
        val f = fixture(AppSettings(rememberedApprovals = listOf(rule)))
        assertEquals(listOf(rule), f.vm.state { it.remembered.isNotEmpty() }.remembered)

        f.vm.revokeRemembered("r1")
        assertTrue(f.vm.state { it.remembered.isEmpty() }.remembered.isEmpty())
        // Undo on the message: the same rule, with its id, scope and expiry.
        f.vm.restoreRemembered(rule)
        assertEquals(listOf(rule), f.vm.state { it.remembered.isNotEmpty() }.remembered)
    }

    @Test
    fun `a save with the vault closed says why, and saves nothing`() = runTest {
        val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler), vault = dev.locus.core.testing.TestVault())
        val vm = host.add(SettingsViewModel(g.settingsRepository, g.tools, g.ssh, g.onDeviceModels, g.onDevice, g.ggufModels, g.chatGpt, g.telegram, g.email, g.reachMe, g.mcpPreference, g.io, g.directory, g.conversations, StoreBuild()))
        val problems = mutableListOf<dev.locus.core.designsystem.UiText?>()
        vm.saveProvider(anthropic, "KEY-A", check = true) { problems += it }.join()
        vm.saveSshHost(dev.locus.core.model.SshHost("h", "box", "10.0.0.5", 22, "me", fingerprint = "SHA256:abc"), "pw", null, null) { problems += it }.join()
        vm.setIntegrationKey(dev.locus.core.agent.integrations.Integrations.brave, "fake-key") { problems += it }.join()
        vm.approveDraft(DraftApproval("gone", anthropic, "KEY-A", emptyMap())) { problems += it }.join()
        assertEquals(4, problems.size)
        assertTrue(problems.all { it is dev.locus.core.designsystem.UiText.Res }, "in the app's language: $problems")
        assertTrue(g.settingsRepository.current().let { it.providers.isEmpty() && it.sshHosts.isEmpty() })
        assertTrue(g.requests.isEmpty())
        // An editor that's closed already: the screen's message says it.
        vm.deleteProvider("a").join()
        assertTrue(vm.failedRemovals.first() is dev.locus.core.designsystem.UiText.Res)
        val removals = listOf<((Result<Unit>) -> Unit) -> Unit>(
            { vm.telegramActions.remove(it) }, { vm.emailActions.remove(it) },
            { vm.reachMeActions.remove(dev.locus.core.data.integrations.ReachMeChannel.GOTIFY, it) },
        )
        for (remove in removals) {
            val answer = kotlinx.coroutines.CompletableDeferred<Result<Unit>>().also { d -> remove { d.complete(it) } }.await()
            assertIs<dev.locus.core.datastore.VaultUnavailableException>(answer.exceptionOrNull())
        }
        val network = host.add(NetworkViewModel(dev.locus.core.data.network.NetworkSettingsRepository(g.context, g.settingsStore, g.secrets)))
        network.setDefaultProxy(dev.locus.core.model.ProxyConfig(dev.locus.core.model.ProxyType.HTTP, "proxy.corp", 3128, hasCredentials = true), "alice" to "fake-pw") { problems += it }.join()
        assertTrue(problems.size == 5 && problems.last() is dev.locus.core.designsystem.UiText.Res)
    }

    @Test
    fun `providers show whether their own key is saved and which is the default`() = runTest {
        val f = fixture()
        f.vm.saveProvider(anthropic, "KEY-A")
        f.vm.saveProvider(openAi, null)
        val s = f.vm.state { it.providers.size == 2 }
        assertEquals(listOf(true, false), s.providers.map { it.hasKey })
        assertEquals(listOf(true, false), s.providers.map { it.isDefault })

        f.vm.setDefault("b")
        f.vm.deleteProvider("a")
        val after = f.vm.state { it.providers.size == 1 }
        assertTrue(after.providers.single().isDefault)
        assertNull(f.graph.secrets.get(SecretStore.providerKey("a")))
    }

    @Test
    fun `Change model saves a provider's model for new chats, and leaves its key and the rest alone`() = runTest {
        val f = fixture()
        f.vm.saveProvider(anthropic, "KEY-A")
        f.vm.saveProvider(openAi, "KEY-B")
        val said = mutableListOf<dev.locus.core.designsystem.UiText?>()
        f.vm.useForNewChats("b", "gpt-next", 400_000) { said += it }.join()
        val s = f.vm.state { rows -> rows.providers.any { it.config.model == "gpt-next" } }
        assertEquals(openAi.copy(model = "gpt-next", contextWindow = 400_000), s.providers.single { it.isDefault }.config)
        assertTrue(s.providers.all { it.hasKey })
        assertEquals(listOf<dev.locus.core.designsystem.UiText?>(null), said)
    }

    /** Its address isn't seen there, so choosing it must not be what confirms it: a key would go to that address. */
    @Test
    fun `Change model doesn't confirm an address that was changed outside Locus`() = runTest {
        val changed = openAi.copy(baseUrl = "https://elsewhere.test/v1", addressUnconfirmed = true)
        val f = fixture(AppSettings(providers = listOf(anthropic, changed), defaultProviderId = "a"))
        val said = mutableListOf<dev.locus.core.designsystem.UiText?>()
        f.vm.useForNewChats("b", "gpt-next", null) { said += it }.join()
        val s = f.vm.state { it.providers.size == 2 }
        assertEquals("a", s.providers.single { it.isDefault }.config.id)
        assertEquals(changed, s.providers.last().config)
        assertTrue(said.single() != null, "and says it wasn't saved")
    }

    @Test
    fun `listing models with a blank key uses the saved one, a typed key wins`() = runTest {
        val f = fixture()
        f.vm.saveProvider(openAi, "SAVED")
        f.graph.http = { respond("""{"data":[{"id":"gpt-x"},{"id":"text-embedding-3"}]}""", headers = headersOf(HttpHeaders.ContentType, "application/json")) }

        var models: Result<List<dev.locus.core.llm.RemoteModel>>? = null
        f.vm.listModels(openAi, "   ") { models = it }.join()
        assertEquals(listOf("gpt-x"), models!!.getOrThrow().map { it.id })
        assertEquals("Bearer SAVED", f.graph.requests.last().headers[HttpHeaders.Authorization])

        f.vm.listModels(openAi, "TYPED") { models = it }.join()
        assertEquals("Bearer TYPED", f.graph.requests.last().headers[HttpHeaders.Authorization])
    }

    @Test
    fun `saving a provider checks it with its model list and says how it went (#553)`() = runTest {
        val f = fixture()
        f.graph.http = { respond("""{"data":[{"id":"gpt-x"},{"id":"gpt-y"}]}""", headers = headersOf(HttpHeaders.ContentType, "application/json")) }
        var check: ProviderCheck? = null
        f.vm.saveProvider(openAi, "GOOD", check = true).join()
        check = f.vm.providerChecks.first().check
        assertEquals(ProviderCheck.Works(2), check)
        // The free list, with the key just saved; never a generation.
        val sent = f.graph.requests.single()
        assertEquals("/v1/models", sent.url.encodedPath)
        assertEquals("Bearer GOOD", sent.headers[HttpHeaders.Authorization])

        f.graph.http = { respond("""{"error":{"message":"Incorrect API key"}}""", io.ktor.http.HttpStatusCode.Unauthorized) }
        f.vm.saveProvider(openAi, "TYPO", check = true).join()
        check = f.vm.providerChecks.first().check
        assertEquals(ProviderCheck.KeyRejected, check)
        assertTrue(check!!.problem)
        // Still saved: the user fixes the key from the same row.
        assertEquals("TYPO", f.graph.secrets.get(SecretStore.providerKey("b")))

        f.graph.http = { throw java.net.UnknownHostException("api.openai.test") }
        f.vm.saveProvider(openAi, null, check = true).join()
        check = f.vm.providerChecks.first().check
        assertEquals(ProviderCheck.Unreachable, check)
    }

    @Test
    fun `OpenRouter's key is checked at its key endpoint, since its model list is public`() = runTest {
        val f = fixture()
        val router = ProviderConfig("r", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "openai/gpt-5")
        f.graph.http = { request ->
            if (request.url.encodedPath.endsWith("/key")) respond("{}", io.ktor.http.HttpStatusCode.Unauthorized)
            else respond("""{"data":[{"id":"openai/gpt-5"}]}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        var check: ProviderCheck? = null
        f.vm.saveProvider(router, "sk-or-wrong", check = true).join()
        check = f.vm.providerChecks.first().check
        assertEquals(ProviderCheck.KeyRejected, check)
        assertEquals("/api/v1/key", f.graph.requests.single().url.encodedPath)
        assertEquals("Bearer sk-or-wrong", f.graph.requests.single().headers[HttpHeaders.Authorization])
    }

    @Test
    fun `saving Bedrock or Vertex says it wasn't checked, never that it works, and asks nothing (#676)`() = runTest {
        val f = fixture()
        // A server that would turn any key down: the built-in list must not be taken for its answer.
        f.graph.http = { respond("""{"error":{"message":"denied"}}""", io.ktor.http.HttpStatusCode.Forbidden) }
        val bedrock = ProviderConfig("bd", "Claude on Bedrock", ApiFormat.ANTHROPIC_MESSAGES, dev.locus.core.model.AnthropicCloud.Bedrock("us-west-2").baseUrl, "anthropic.claude-opus-5-5")
        val vertex = ProviderConfig("vx", "Claude on Vertex", ApiFormat.ANTHROPIC_MESSAGES, dev.locus.core.model.AnthropicCloud.Vertex("my-project", "global").baseUrl, "claude-opus-5-5")
        for (cloud in listOf(bedrock, vertex)) {
            f.vm.saveProvider(cloud, "fake-cloud-key", check = true).join()
            val check = f.vm.providerChecks.first().check
            assertEquals(ProviderCheck.NotChecked, check, cloud.name)
            assertFalse(check.problem)
        }
        assertTrue(f.graph.requests.isEmpty(), f.graph.requests.map { it.url }.toString())

        // Without a key it's still the missing key that's reported, as for any provider.
        f.vm.saveProvider(bedrock.copy(id = "bd2"), null, check = true).join()
        assertIs<ProviderCheck.Failed>(f.vm.providerChecks.first().check)

        // Anthropic's own API is still checked with its list.
        f.graph.http = { respond("""{"data":[{"id":"claude-x"}]}""", headers = headersOf(HttpHeaders.ContentType, "application/json")) }
        f.vm.saveProvider(anthropic, "KEY-A", check = true).join()
        assertEquals(ProviderCheck.Works(1), f.vm.providerChecks.first().check)
    }

    @Test
    fun `a phone model is saved with nothing to check`() = runTest {
        val f = fixture()
        val phone = ProviderConfig("p", "On this phone", ApiFormat.ON_DEVICE, "", "gemma-4-e2b", requiresKey = false)
        var check: ProviderCheck? = null
        f.vm.saveProvider(phone, null, check = true).join()
        check = f.vm.providerChecks.first().check
        assertEquals(ProviderCheck.Saved, check)
        assertTrue(f.graph.requests.isEmpty())
    }

    @Test
    fun `Remove says what really goes, by key, sign-in and whether it's the last provider`() {
        assertEquals(R.string.settings_models_remove_message_key, removeProviderMessage(signsIn = false, hasKey = true, last = false))
        assertEquals(R.string.settings_models_remove_message_keyless, removeProviderMessage(signsIn = false, hasKey = false, last = false))
        assertEquals(R.string.settings_models_remove_message_last, removeProviderMessage(signsIn = false, hasKey = false, last = true))
        assertEquals(R.string.settings_models_remove_message_key_last, removeProviderMessage(signsIn = false, hasKey = true, last = true))
        assertEquals(R.string.settings_models_remove_message_chatgpt, removeProviderMessage(signsIn = true, hasKey = false, last = false))
        assertEquals(R.string.settings_models_remove_message_chatgpt_last, removeProviderMessage(signsIn = true, hasKey = false, last = true))
    }

    @Test
    fun `a listing failure comes back as a result, not a crash`() = runTest {
        val f = fixture()
        var models: Result<List<dev.locus.core.llm.RemoteModel>>? = null
        f.vm.listModels(openAi, "k") { models = it }.join()
        assertTrue(models!!.isFailure)
        assertTrue("404" in models!!.exceptionOrNull()!!.message.orEmpty())
    }

    @Test
    fun `tool permissions show the default, and choosing the default clears the override`() = runTest {
        val f = fixture()
        val s = f.vm.state { it.tools.isNotEmpty() }
        val write = s.tools.first { it.name == "write_file" }
        assertEquals(ToolRisk.WRITE, write.risk)
        assertEquals(ToolPolicy.ASK, write.policy)
        assertTrue(write.isDefault)
        assertTrue(s.tools.first { it.name == "read_file" }.let { it.policy == ToolPolicy.ALLOW && it.isDefault })
        assertEquals(s.tools.map { it.name }.sorted(), s.tools.map { it.name })

        f.vm.setPolicy(write, ToolPolicy.ALLOW)
        val allowed = f.vm.state { st -> st.tools.first { it.name == "write_file" }.policy == ToolPolicy.ALLOW }.tools.first { it.name == "write_file" }
        assertFalse(allowed.isDefault)
        assertEquals(ToolPolicy.ALLOW, f.graph.settingsRepository.current().toolPolicies["write_file"])

        f.vm.setPolicy(allowed, ToolPolicy.ASK)
        f.vm.state { st -> st.tools.first { it.name == "write_file" }.isDefault }
        assertFalse("write_file" in f.graph.settingsRepository.current().toolPolicies)
    }

    @Test
    fun `the hub sees telegram remote mode while it's on`() = runTest {
        val f = fixture()
        assertEquals(null, f.vm.state { !it.loading }.telegramRemote.switchesOffAt)
        // Not compared with the clock after the fact: a slow run would eat into the margin. It's at least 30 min after it was switched on.
        val switchedOn = System.currentTimeMillis()
        f.vm.telegramActions.setRemoteMode(true, 30 * 60_000L)
        val on = f.vm.state { it.telegramRemote.inbound }
        assertTrue(on.telegramRemote.switchesOffAt!! >= switchedOn + 30 * 60_000L, "${on.telegramRemote.switchesOffAt} vs $switchedOn")
        f.vm.telegramActions.setRemoteMode(false, 0)
        assertEquals(null, f.vm.state { !it.telegramRemote.inbound }.telegramRemote.switchesOffAt)
    }

    @Test
    fun `the Matrix sheet tests, refuses an encrypted room, saves, lists and reads back the channel`() = runTest {
        val f = fixture()
        val token = "syt_Ym90_AbCdEfGhIjKlMnOpQrSt_0a1b2c"
        val room = "!AbCdEf:example.org"
        var encrypted = true
        f.graph.http = { req ->
            val path = req.url.encodedPath
            when {
                path.endsWith("/account/whoami") -> respond("""{"user_id":"@locus:example.org"}""")
                path.endsWith("/joined_rooms") -> respond("""{"joined_rooms":["$room"]}""")
                path.endsWith("/state/m.room.encryption/") ->
                    if (encrypted) respond("""{"algorithm":"m.megolm.v1.aes-sha2"}""") else respond("""{"errcode":"M_NOT_FOUND","error":"none"}""", io.ktor.http.HttpStatusCode.NotFound)
                "/send/m.room.message/" in path -> respond("""{"event_id":"${'$'}e"}""")
                else -> respond("", io.ktor.http.HttpStatusCode.NotFound)
            }
        }
        val actions = f.vm.reachMeActions
        val matrix = dev.locus.core.data.integrations.ReachMeChannel.MATRIX
        suspend fun test(): Result<String> = kotlinx.coroutines.CompletableDeferred<Result<String>>().also { d -> actions.matrixTest("matrix.example.org", token, room) { d.complete(it) } }.await()
        suspend fun save(): Result<Unit> = kotlinx.coroutines.CompletableDeferred<Result<Unit>>().also { d -> actions.matrixSave("matrix.example.org", token, room) { d.complete(it) } }.await()

        // An encrypted room: the sheet's failure is the encrypted refusal, and nothing is saved.
        val refused = save().exceptionOrNull()
        assertNotNull(refused)
        assertEquals(dev.locus.core.data.R.string.data_reachme_matrix_encrypted, ((refused as dev.locus.core.data.connectors.ServiceSetupException).text as dev.locus.core.linux.EngineText.Res).id)
        assertNull(f.graph.secrets.get(SecretStore.connectorSecret(Integrations.matrix.secret)))

        encrypted = false
        assertEquals("@locus:example.org", test().getOrThrow())
        save().getOrThrow()
        // Settings → Integrations lists it as connected, and the sheet reopens with the address and room.
        assertTrue(f.vm.state { s -> s.integrations.any { it.first == Integrations.matrix && it.second } }.integrations.isNotEmpty())
        val saved = kotlinx.coroutines.CompletableDeferred<dev.locus.core.ui.ReachMeActions.Saved?>().also { d -> actions.saved(matrix) { d.complete(it) } }.await()
        assertEquals(dev.locus.core.ui.ReachMeActions.Saved("https://matrix.example.org", hasSecret = true, room = room), saved)
    }

    @Test
    fun `in Auto, choosing Ask is kept as a choice, and Let Auto decide takes only those back`() = runTest {
        val f = fixture()
        suspend fun stored() = f.graph.settingsRepository.current().toolPolicies
        f.vm.setReviewerMode(ReviewerMode.AUTO)
        val write = f.vm.state { it.reviewerMode == ReviewerMode.AUTO && it.tools.isNotEmpty() }.tools.first { it.name == "write_file" }
        assertTrue(write.autoDecides)

        f.vm.setPolicy(write, ToolPolicy.ASK).join()
        assertEquals(ToolPolicy.ASK, stored()["write_file"])
        val chosen = f.vm.state { st -> st.tools.any { it.name == "write_file" && !it.isDefault } }.tools
        assertFalse(chosen.first { it.name == "write_file" }.autoDecides)

        f.vm.setPolicy(chosen.first { it.name == "run_command" }, ToolPolicy.DENY).join()
        f.vm.letAutoDecide().join()
        assertEquals(mapOf("run_command" to ToolPolicy.DENY), stored())

        f.vm.askAgain(setOf("write_file")).join()
        assertEquals(ToolPolicy.ASK, stored()["write_file"])
    }

    @Test
    fun `reviewer and assistant options are saved`() = runTest {
        val f = fixture()
        f.vm.setReviewerMode(ReviewerMode.REVIEW_ALL_BUT_READS)
        f.vm.setReviewerApprovesOutward(true)
        f.vm.setAutoTitle(false)
        f.vm.setSuggestFollowUps(false)
        f.vm.setReflectAfterTasks(false)
        f.vm.setSubagentReportsContinue(false)
        f.vm.setClearColdToolResults(false)
        f.vm.setScheduledMaxSteps(100)
        f.vm.setModelCatalog(true)
        f.vm.setHelperModel("a", " small-model ")
        f.vm.saveInstructions("Be brief.")
        val s = f.vm.state { it.customInstructions == "Be brief." }
        assertEquals(ReviewerMode.REVIEW_ALL_BUT_READS, s.reviewerMode)
        assertTrue(s.reviewerApprovesOutward && s.modelCatalog)
        assertFalse(s.autoTitle || s.suggestFollowUps || s.reflectAfterTasks || s.subagentReportsContinue || s.clearColdToolResults)
        assertEquals(100, s.scheduledMaxSteps)
        assertEquals("a", s.helperProviderId)
        assertEquals("small-model", s.helperModel)
    }

    @Test
    fun `the AI agent line is on, names nobody, and keeps a name on one line`() = runTest {
        val f = fixture()
        assertEquals(dev.locus.core.model.AiDisclosure(enabled = true, name = ""), f.vm.state { !it.loading }.aiDisclosure)
        f.vm.setAiDisclosure(dev.locus.core.model.AiDisclosure(true, " Ana\r\nBcc: x "))
        assertEquals("Ana Bcc: x", f.vm.state { it.aiDisclosure.name.isNotEmpty() }.aiDisclosure.name)
        f.vm.setAiDisclosure(dev.locus.core.model.AiDisclosure(false, "Ana"))
        f.vm.state { !it.aiDisclosure.enabled }
        assertEquals(dev.locus.core.model.AiDisclosure(false, "Ana"), f.graph.settingsRepository.current().aiDisclosure)
    }

    @Test
    fun `ask before saving to memory is saved and read back`() = runTest {
        val f = fixture()
        assertEquals(dev.locus.core.model.MemoryApproval.OUTSIDE_CONTENT, f.vm.state { !it.loading }.memoryApproval)
        f.vm.setMemoryApproval(dev.locus.core.model.MemoryApproval.ALWAYS)
        f.vm.state { it.memoryApproval == dev.locus.core.model.MemoryApproval.ALWAYS }
        assertEquals(dev.locus.core.model.MemoryApproval.ALWAYS, f.graph.settingsRepository.current().memoryApproval)
        f.vm.setMemoryApproval(dev.locus.core.model.MemoryApproval.OUTSIDE_CONTENT)
        f.vm.state { it.memoryApproval == dev.locus.core.model.MemoryApproval.OUTSIDE_CONTENT }
    }

    @Test
    fun `integration keys show as set without exposing them`() = runTest {
        val f = fixture()
        val tavily = Integrations.all.first { it.id == "tavily" }
        f.vm.setIntegrationKey(tavily, " tvly-1 ")
        val s = f.vm.state { st -> st.integrations.any { it.second } }
        assertEquals(listOf("tavily"), s.integrations.filter { it.second }.map { it.first.id })
        assertEquals("tvly-1", f.graph.secrets.get(SecretStore.connectorSecret(tavily.secret)))
    }

    @Test
    fun `a ChatGPT sign-in that was never saved is forgotten, a saved provider's is kept`() = runTest {
        val chatGpt = ProviderConfig("c", "ChatGPT", ApiFormat.CHATGPT, "https://chatgpt.test", "", requiresKey = false)
        val f = fixture(AppSettings(providers = listOf(chatGpt)))
        f.graph.secrets.put(SecretStore.chatGptAccount("c"), "{}")
        f.graph.secrets.put(SecretStore.chatGptAccount("unsaved"), "{}")
        f.graph.secrets.put(SecretStore.chatGptSession("c"), "{}")

        assertEquals(setOf("c"), f.vm.state { it.chatGptAccounts.isNotEmpty() }.chatGptAccounts.keys)
        f.vm.discardChatGpt("unsaved").join()
        f.vm.discardChatGpt("c").join()
        assertNull(f.graph.secrets.get(SecretStore.chatGptAccount("unsaved")))
        assertNotNull(f.graph.secrets.get(SecretStore.chatGptAccount("c")))
    }

    @Test
    fun `SSH hosts are saved with their credentials and removed with them`() = runTest {
        val f = fixture()
        val host = dev.locus.core.model.SshHost("h", "box", "10.0.0.5", user = "me", fingerprint = "SHA256:x")
        f.vm.saveSshHost(host, "pw", null, null)
        assertEquals(listOf(host), f.vm.state { it.sshHosts.isNotEmpty() }.sshHosts)
        assertEquals("pw", f.graph.secrets.get(SecretStore.sshPassword("h")))
        f.vm.deleteSshHost("h")
        f.vm.state { it.sshHosts.isEmpty() }
        assertNull(f.graph.secrets.get(SecretStore.sshPassword("h")))
    }

    @Test
    fun `on-device models are listed with their state`() = runTest {
        val s = fixture().vm.state { it.onDeviceModels.isNotEmpty() }
        assertEquals(listOf("gemma-4-e2b", "gemma-4-e4b"), s.onDeviceModels.map { it.first.id })
    }

    @Test
    fun `a provider on the old high default is offered the model's own effort until the user answers`() = runTest {
        val opus = ProviderConfig("o", "Claude", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.test", "claude-opus-5-5", effort = "high")
        val gpt = ProviderConfig("g", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.test/v1", "gpt-6", effort = "high")
        val f = fixture(AppSettings(providers = listOf(opus, gpt), defaultProviderId = "o"))
        val chat = f.graph.conversations.create("o").also { f.graph.conversations.appendUserMessage(it.id, "Hi") }

        val offered = f.vm.state { it.providers.size == 2 }
        assertEquals(listOf(true, true), offered.providers.map { it.offersModelDefault })
        assertEquals(listOf(dev.locus.core.model.Effort.MEDIUM, dev.locus.core.model.Effort.MEDIUM), offered.providers.map { it.modelEffort })

        // Keep High: nothing changes but the answer, which persists.
        f.vm.keepProviderEffort("g").join()
        val kept = f.vm.state { s -> s.providers.none { it.config.id == "g" && it.offersModelDefault } }
        assertEquals("high", kept.providers.first { it.config.id == "g" }.config.effort)
        assertTrue("g" in f.graph.settingsRepository.current().effortChosen)

        // The tap: the provider sends no effort for new chats; the chat that already talked keeps High.
        f.vm.useModelDefaultEffort("o").join()
        val moved = f.vm.state { s -> s.providers.none { it.offersModelDefault } }
        assertEquals("", moved.providers.first { it.config.id == "o" }.config.effort)
        assertEquals(dev.locus.core.model.Effort.HIGH, f.graph.conversations.get(chat.id)?.effort)
    }

    @Test
    fun `the Play build never starts a ChatGPT sign-in`() = runTest {
        val f = fixture(store = StoreBuild(chatGptPlanOffered = false))
        var result: Result<Boolean>? = null
        assertNull(f.vm.signInChatGpt("openai-plan") { result = it })
        assertTrue(result?.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }
}
