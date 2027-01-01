package dev.locus.feature.onboarding

import dev.locus.core.designsystem.UiText
import kotlin.test.assertIs
import androidx.lifecycle.SavedStateHandle
import dev.locus.core.agent.home.AgentHome.PersonaFile
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProviderPresets
import dev.locus.core.model.SetupItem
import dev.locus.core.model.SshAuth
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** First-run setup over the real repositories: steps, the model step, the check, SSH and finishing. */
class OnboardingViewModelTest {
    /**
     * Main runs on its own scheduler, apart from the test's: the view model's jobs have timeouts, and
     * the test's virtual clock jumps ahead while a real HTTP or IO call is out, which would fire them.
     */
    @get:Rule
    val main = MainDispatcherRule(UnconfinedTestDispatcher(TestCoroutineScheduler()))

    private val host = ViewModelHost()

    /** runTest on its own scheduler (see [main]) that clears the view models at the end, before Main is reset. */
    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest(StandardTestDispatcher(TestCoroutineScheduler())) {
        try {
            body()
        } finally {
            host.clear()
        }
    }

    private val anthropic = ProviderPresets.all.first { it.format == ApiFormat.ANTHROPIC_MESSAGES }

    private fun TestScope.vm(graph: TestGraph, saved: SavedStateHandle = SavedStateHandle(), store: dev.locus.core.data.store.StoreBuild = dev.locus.core.data.store.StoreBuild()) = host.add(OnboardingViewModel(
        saved, graph.settingsRepository, graph.tools, graph.onDeviceModels, graph.onDevice, graph.linux, graph.linuxSetup, graph.ssh,
        graph.library, graph.conversations, graph.home, graph.access, graph.chatGpt, graph.helper, graph.telegram, graph.email, graph.reachMe, graph.updates(), graph.io, store,
    )).also { runCurrent() }

    /**
     * Waits for work the view model hands to real dispatchers (IO, the HTTP engine) to come back. The
     * test body suspends instead of blocking, so the test dispatcher keeps running what returns to Main.
     */
    private suspend fun settle(done: () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(10_000) { while (!done()) delay(5) }
    }

    @Test
    fun `Telegram is offered, and connected only once a token and chat that parse are saved`() = runTest {
        val g = TestGraph(backgroundScope)
        val model = vm(g)
        fun telegram(state: OnboardingUiState) = state.integrations.firstOrNull { it.first.id == "telegram" }
        val offered = model.uiState.first { it.integrations.isNotEmpty() }
        assertEquals(false, telegram(offered)?.second)
        assertTrue(offered.integrations.any { it.first.id == "tavily" })

        // A bare token, as a plain key field would save, can't deliver anything: not Connected.
        g.secrets.put(SecretStore.connectorSecret("telegram"), TELEGRAM_TOKEN)
        assertEquals(false, telegram(model.uiState.first { s -> telegram(s) != null })?.second)

        // Saving through the sheet's actions (the same ones Settings uses) connects it.
        var saved: Result<Unit>? = null
        model.telegram.save(TELEGRAM_TOKEN, 42L) { saved = it }
        settle { saved != null }
        assertTrue(saved!!.isSuccess)
        assertEquals(true, telegram(model.uiState.first { s -> telegram(s)?.second == true })?.second)
    }

    @Test
    fun `steps move forward and back and survive process death, with consent`() = runTest {
        val g = TestGraph(backgroundScope)
        val saved = SavedStateHandle()
        val first = vm(g, saved)
        assertEquals(Step.Intro, first.step)
        assertFalse(first.back())
        first.next()
        first.agree(true)
        first.next()
        assertEquals(Step.Provider, first.step)
        assertTrue(first.back())
        assertEquals(Step.Privacy, first.step)

        // A new ViewModel from the same saved state, as after the process was killed.
        val restored = vm(g, saved)
        assertEquals(Step.Privacy, restored.step)
        assertTrue(restored.consent)
        first.go(Step.Done)
        first.next()
        assertEquals(Step.Done, first.step)
    }

    @Test
    fun `an API key typed on the model step is never put in saved state`() = runTest {
        val g = TestGraph(backgroundScope)
        val saved = SavedStateHandle()
        val vm = vm(g, saved)
        vm.pickPreset(anthropic)
        vm.editProvider { it.copy(key = "sk-ant-secret", model = "claude-x") }
        vm.next()
        assertTrue(saved.keys().none { key -> saved.get<Any?>(key).toString().contains("sk-ant-secret") })
        assertEquals(setOf("step"), saved.keys())
    }

    @Test
    fun `a provider draft can be saved only with what it needs`() {
        val onDevice = ProviderDraft(ProviderPresets.all.first { it.format == ApiFormat.ON_DEVICE })
        assertTrue(onDevice.canSave)
        assertFalse(onDevice.canListModels)

        val keyed = ProviderDraft(anthropic, model = "claude")
        assertFalse(keyed.canSave)
        assertTrue(keyed.copy(key = "k").canSave)
        assertFalse(keyed.copy(key = "  ").canListModels)
        assertFalse(keyed.copy(key = "k", model = " ").canSave)

        val chatGpt = ProviderDraft(ProviderPresets.all.first { it.format == ApiFormat.CHATGPT }, model = "gpt")
        assertFalse(chatGpt.copy(key = "a key doesn't help").canSave)
        assertTrue(chatGpt.copy(signedIn = true).canSave)

        val local = ProviderDraft(ProviderPresets.all.first { it.name.startsWith("Ollama") }, model = "llama", baseUrl = " http://10.0.0.2:11434/v1/ ")
        assertTrue(local.canSave)
        assertEquals("http://10.0.0.2:11434/v1", local.config().baseUrl)
        assertEquals("On this phone", onDevice.config().name)
    }

    @Test
    fun `Bedrock and Vertex drafts save the cloud address, and only with valid fields and key`() {
        val bedrock = ProviderDraft(ProviderPresets.all.single { it.name == ProviderPresets.BEDROCK }, key = "fake-bedrock-key")
        assertEquals(dev.locus.core.model.CloudKind.BEDROCK, bedrock.cloudForm?.kind)
        assertFalse(bedrock.canSave)
        val typed = bedrock.withCloud(bedrock.cloudForm!!.copy(region = "us-west-2"))
        assertTrue(typed.canSave)
        assertEquals("https://bedrock-mantle.us-west-2.api.aws/anthropic", typed.config().baseUrl)
        assertEquals("anthropic.claude-opus-5-5", typed.config().model)
        assertFalse(typed.withCloud(typed.cloudForm!!.copy(region = "oregon")).canSave)

        val vertex = ProviderDraft(ProviderPresets.all.single { it.name == ProviderPresets.VERTEX }, key = "fake-access-token")
        val filled = vertex.withCloud(vertex.cloudForm!!.copy(project = "my-project"))
        assertTrue(filled.canSave)
        assertEquals(dev.locus.core.model.AnthropicCloud.Vertex("my-project", "global").baseUrl, filled.config().baseUrl)
        // A paste that looks like a key file but isn't one can't be saved.
        assertFalse(filled.copy(key = "{\"type\":\"authorized_user\"}").canSave)
        assertNull(ProviderDraft(ProviderPresets.all.single { it.name == "Anthropic" }).cloudForm)
    }

    @Test
    fun `an Azure draft saves the v1 address and the deployment, and only once both are valid`() {
        val azure = ProviderDraft(ProviderPresets.all.single { it.name == ProviderPresets.AZURE }, key = "fake-key")
        assertTrue(azure.azure)
        assertFalse(azure.canSave)
        val pasted = azure.withAzure(azure.azureForm.withEndpoint("https://my-res.openai.azure.com/openai/deployments/gpt-5-mini/chat/completions?api-version=2024-10-21"))
        assertTrue(pasted.canSave)
        assertFalse(pasted.canListModels, "Azure's list names models, not deployments")
        val config = pasted.config()
        assertEquals("https://my-res.openai.azure.com/openai/v1", config.baseUrl)
        assertEquals("gpt-5-mini", config.model)
        assertEquals(ApiFormat.OPENAI_CHAT, config.format)
        assertFalse(pasted.withAzure(pasted.azureForm.withEndpoint("http://my-res.openai.azure.com")).canSave)
        assertFalse(pasted.withAzure(pasted.azureForm.copy(deployment = "")).canSave)
        assertFalse(pasted.copy(key = "").canSave)
    }

    @Test
    fun `saving the provider stores its key under its own id and makes it the default`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id))
        val vm = vm(g)
        vm.pickPreset(anthropic)
        vm.saveProvider() // no key or model yet: nothing happens
        assertFalse(vm.providerSave.running)
        vm.editProvider { it.copy(key = " sk-ant-1 ", model = "claude-x") }
        vm.saveProvider()
        settle { vm.providerSave.result != null || vm.providerSave.error != null }

        // Saved: the form has closed, and the new model is the default.
        assertNull(vm.provider)
        val id = g.settingsRepository.current().defaultProviderId!!
        assertEquals("claude-x", g.settingsRepository.current().providers.single { it.id == id }.model)
        assertEquals("sk-ant-1", g.secrets.get(SecretStore.providerKey(id)))
        assertNull(g.secrets.get(SecretStore.providerKey(ScriptedProvider.config.id)))
    }

    @Test
    fun `saving checks the key with the free model list, so a typo shows before Quick start finishes (#553)`() = runTest {
        val g = TestGraph(backgroundScope)
        g.http = { respond("""{"type":"error","error":{"type":"authentication_error"}}""", HttpStatusCode.Unauthorized) }
        val vm = vm(g)
        vm.pickPreset(anthropic)
        vm.editProvider { it.copy(key = "sk-ant-typo", model = "claude-x") }
        vm.saveProvider()
        settle { vm.providerSave.result != null || vm.providerSave.error != null }
        assertEquals(UiText.Res(R.string.onboarding_provider_saved_rejected, "Anthropic"), vm.providerSave.error)
        assertEquals("/v1/models", g.requests.single().url.encodedPath)
        // The key is there to fix, and nothing says Connected.
        assertEquals("sk-ant-typo", vm.provider?.key)
        assertEquals(ModelCheck.Rejected, vm.modelCheck)
    }

    @Test
    fun `only a check that passed says Connected`() = runTest {
        suspend fun check(body: String, status: HttpStatusCode): Pair<ModelCheck?, UiText?> {
            val g = TestGraph(backgroundScope)
            g.http = { respond(body, status) }
            val vm = vm(g)
            vm.pickPreset(anthropic)
            vm.editProvider { it.copy(key = "sk-ant-1", model = "claude-x") }
            vm.saveProvider()
            settle { vm.providerSave.result != null || vm.providerSave.error != null }
            return vm.modelCheck to vm.providerSave.result
        }
        assertEquals(ModelCheck.Connected to UiText.Res(R.string.onboarding_provider_saved_default), check("""{"data":[{"id":"claude-x","display_name":"X","type":"model"}],"has_more":false}""", HttpStatusCode.OK))
        // A server's own trouble, or a page that isn't a model list, proves nothing.
        assertEquals(ModelCheck.NotChecked to UiText.Res(R.string.onboarding_provider_saved_unclear, "Anthropic"), check("oops", HttpStatusCode.InternalServerError))
        assertEquals(ModelCheck.NotChecked to UiText.Res(R.string.onboarding_provider_saved_unclear, "Anthropic"), check("<html>Sign in to the hotel's Wi-Fi</html>", HttpStatusCode.OK))
    }

    @Test
    fun `saving Bedrock or Vertex says the key wasn't checked, never that it's the plain saved default (#676)`() = runTest {
        for ((preset, form) in listOf<Pair<String, (dev.locus.core.model.CloudForm) -> dev.locus.core.model.CloudForm>>(
            ProviderPresets.BEDROCK to { it.copy(region = "us-west-2") },
            ProviderPresets.VERTEX to { it.copy(project = "my-project") },
        )) {
            val g = TestGraph(backgroundScope)
            // Whatever a server would say, nothing is asked: the list there is built in, and every other request is paid.
            g.http = { respond("""{"type":"error","error":{"type":"authentication_error"}}""", HttpStatusCode.Unauthorized) }
            val vm = vm(g)
            vm.pickPreset(ProviderPresets.all.single { it.name == preset })
            vm.editProvider { it.withCloud(form(it.cloudForm!!)).copy(key = "fake-cloud-key") }
            vm.saveProvider()
            settle { vm.providerSave.result != null || vm.providerSave.error != null }
            assertEquals(UiText.Res(R.string.onboarding_provider_saved_not_checked, preset), vm.providerSave.result, preset)
            assertNull(vm.providerSave.error, preset)
            assertEquals(ModelCheck.NotChecked, vm.modelCheck, preset)
            assertTrue(g.requests.isEmpty(), "$preset: ${g.requests.map { it.url }}")
        }
    }

    @Test
    fun `Change key opens the saved model's form without its key, and keeps its other settings`() = runTest {
        val saved = anthropic.let { ProviderDraft(it, id = "mine", model = "claude-x") }.config().copy(effort = "high", maxOutputTokens = 9_000)
        val g = TestGraph(backgroundScope, AppSettings(providers = listOf(saved), defaultProviderId = "mine"))
        val vm = vm(g)
        vm.go(Step.Done)
        vm.changeKey(saved)
        assertEquals(Step.Provider, vm.step)
        assertEquals("", vm.provider?.key)
        assertEquals("claude-x", vm.provider?.model)
        vm.editProvider { it.copy(key = "sk-ant-2") }
        vm.saveProvider()
        settle { vm.providerSave.result != null || vm.providerSave.error != null }
        assertEquals(listOf(saved), g.settingsRepository.current().providers)
        assertEquals("sk-ant-2", g.secrets.get(SecretStore.providerKey("mine")))
    }

    @Test
    fun `picking the on-device preset picks the first on-device model`() = runTest {
        val vm = vm(TestGraph(backgroundScope))
        vm.pickPreset(ProviderPresets.all.first { it.format == ApiFormat.ON_DEVICE })
        assertEquals("gemma-4-e2b", vm.provider?.model)
        vm.pickPreset(null)
        assertNull(vm.provider)
    }

    @Test
    fun `models are listed for the draft with the key typed in it`() = runTest {
        val g = TestGraph(backgroundScope)
        g.http = { respond("""{"data":[{"id":"claude-b"},{"id":"claude-a"}]}""", headers = headersOf(HttpHeaders.ContentType, "application/json")) }
        val vm = vm(g)
        vm.pickPreset(anthropic)
        vm.loadModels() // no key yet
        assertTrue(g.requests.isEmpty())
        vm.editProvider { it.copy(key = "typed") }
        vm.loadModels()
        settle { vm.modelList.result != null || vm.modelList.error != null }
        assertEquals(listOf("claude-a", "claude-b"), vm.remoteModels.map { it.id })
        assertEquals(UiText.Plural(R.plurals.onboarding_provider_models_found, 2), vm.modelList.result)
        assertEquals("typed", g.requests.single().headers["x-api-key"])
    }

    @Test
    fun `the check step sends one small request to the default model`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id))
        g.script(ScriptedProvider.text("Ready when you are!"))
        val vm = vm(g)
        vm.testModel()
        settle { !vm.modelTest.running }
        // "Test Model: “Ready when you are!” · 0.4 s": the model by name, its reply as written, and how long it took.
        val result = assertIs<UiText.Res>(vm.modelTest.result, vm.modelTest.toString())
        assertEquals(R.string.onboarding_test_model_reply, result.id)
        assertEquals(listOf("Test Model", UiText.Plain("Ready when you are!")), result.args.take(2))
        assertIs<Double>(result.args[2])
        assertEquals(1, g.requests.size)
    }

    @Test
    fun `the check explains what is missing instead of failing silently`() = runTest {
        val vm = vm(TestGraph(backgroundScope))
        vm.testModel()
        settle { !vm.modelTest.running }
        assertEquals(UiText.Res(R.string.onboarding_test_no_model), vm.modelTest.error)

        val keyed = TestGraph(backgroundScope, AppSettings(providers = listOf(dev.locus.core.model.ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://x.test", "m")), defaultProviderId = "a"))
        val noKey = vm(keyed)
        noKey.testModel()
        settle { !noKey.modelTest.running }
        // Worded from resources in the app's language (in English: "Anthropic has no API key. Add it in Settings → Models.").
        assertEquals(UiText.Res(dev.locus.core.data.R.string.data_provider_no_key, "Anthropic"), noKey.modelTest.error, noKey.modelTest.toString())
        assertTrue(keyed.requests.isEmpty())
    }

    @Test
    fun `running setup again keeps hand-tuned permissions unless a profile is picked over them (#552)`() = runTest {
        val custom = mapOf("browser_open" to ToolPolicy.ALLOW, "run_command" to ToolPolicy.ALLOW, "memory_save" to ToolPolicy.ASK)
        val g = TestGraph(backgroundScope, AppSettings(toolPolicies = custom))
        val vm = vm(g)
        settle { vm.permissionsLoaded }
        // Matches no profile: nothing is shown as picked, and leaving the step changes nothing.
        assertTrue(vm.customPermissions)
        assertNull(vm.shownProfile)
        assertFalse(vm.replacesCustom)
        vm.applyProfile()
        runCurrent()
        assertEquals(custom, g.settingsRepository.current().toolPolicies)

        // Picking one says it replaces them; going back to "keep" undoes the pick.
        vm.pickProfile(PermissionProfile.Balanced)
        assertEquals(PermissionProfile.Balanced, vm.shownProfile)
        assertTrue(vm.replacesCustom)
        vm.keepCurrentPermissions()
        assertNull(vm.shownProfile)
        assertFalse(vm.replacesCustom)
        vm.applyProfile()
        runCurrent()
        assertEquals(custom, g.settingsRepository.current().toolPolicies)
    }

    @Test
    fun `running setup again shows the profile the permissions already match`() = runTest {
        val g = TestGraph(backgroundScope)
        g.settingsRepository.setToolPolicies(PermissionProfile.Careful.overrides(g.tools.registry.all))
        val vm = vm(g)
        settle { vm.permissionsLoaded }
        assertFalse(vm.customPermissions)
        assertEquals(PermissionProfile.Careful, vm.shownProfile)
        // A first run: no overrides, which is Balanced.
        val fresh = vm(TestGraph(backgroundScope))
        settle { fresh.permissionsLoaded }
        assertEquals(PermissionProfile.Balanced, fresh.shownProfile)
        assertFalse(fresh.customPermissions)
    }

    @Test
    fun `Autonomous turns Auto on, and Auto switched by hand is a choice of the user's own`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(reviewerMode = ReviewerMode.REVIEW_ALL_BUT_READS))
        val vm = vm(g)
        settle { vm.permissionsLoaded }
        vm.pickProfile(PermissionProfile.Autonomous)
        vm.applyProfile()
        settle { g.settingsStore.value.reviewerMode == ReviewerMode.AUTO }
        assertEquals(PermissionProfile.Autonomous, vm.shownProfile)
        // Turned off in Settings: no longer what Autonomous says, so it's kept unless a profile is picked.
        g.settingsRepository.setAuto(false)
        settle { vm.customPermissions }
        assertNull(vm.shownProfile)
        // Back on, then Balanced: Auto goes off, and the reviewer is what it was before.
        g.settingsRepository.setAuto(true)
        vm.pickProfile(PermissionProfile.Balanced)
        vm.applyProfile()
        settle { g.settingsStore.value.toolPolicies.isEmpty() }
        assertEquals(ReviewerMode.REVIEW_ALL_BUT_READS, g.settingsStore.value.reviewerMode)
    }

    @Test
    fun `a permission profile is applied when the privacy step is left`() = runTest {
        val g = TestGraph(backgroundScope)
        val vm = vm(g)
        vm.applyProfile() // none picked: nothing changes
        runCurrent()
        assertTrue(g.settingsRepository.current().toolPolicies.isEmpty())
        vm.pickProfile(PermissionProfile.Careful)
        vm.applyProfile()
        settle { g.settingsStore.value.toolPolicies.isNotEmpty() }
        assertEquals(ToolPolicy.ASK, g.settingsRepository.current().toolPolicies["browser_open"])
    }

    @Test
    fun `changing an SSH address forgets the confirmed fingerprint`() = runTest {
        val g = TestGraph(backgroundScope)
        val vm = vm(g)
        vm.editSsh { it.copy(host = "10.0.0.5", user = "me") }
        vm.editSsh { it.copy(fingerprint = "SHA256:abc") }
        vm.editSsh { it.copy(alias = "box") }
        assertEquals("SHA256:abc", vm.sshDraft.fingerprint)
        vm.editSsh { it.copy(port = "2222") }
        assertNull(vm.sshDraft.fingerprint)
        vm.saveSsh() // unconfirmed: not saved
        runCurrent()
        assertTrue(g.settingsRepository.current().sshHosts.isEmpty())

        // A key pasted before switching to a password isn't saved.
        vm.editSsh { it.copy(fingerprint = "SHA256:def", privateKey = "KEY") }
        vm.editSsh { it.copy(method = SshAuth.PASSWORD, password = "pw") }
        vm.saveSsh()
        settle { vm.sshSave.result != null }
        val host = g.settingsRepository.current().sshHosts.single()
        assertEquals(2222, host.port)
        assertEquals("password", host.auth)
        assertEquals("SHA256:def", host.fingerprint)
        assertEquals("pw", g.secrets.get(SecretStore.sshPassword(host.id)))
        assertNull(g.secrets.get(SecretStore.sshPrivateKey(host.id)))
        assertEquals(SshDraft(), vm.sshDraft)
    }

    @Test
    fun `an SSH machine can be added without authentication`() = runTest {
        val g = TestGraph(backgroundScope)
        val vm = vm(g)
        vm.editSsh { it.copy(host = "10.0.0.6", user = "guest", method = SshAuth.NONE) }
        vm.editSsh { it.copy(fingerprint = "SHA256:xyz") }
        assertTrue(vm.sshDraft.canSave)
        vm.saveSsh()
        settle { vm.sshSave.result != null }
        val host = g.settingsRepository.current().sshHosts.single()
        assertEquals(SshAuth.NONE, host.authMethod)
        assertNull(g.secrets.get(SecretStore.sshPassword(host.id)))
        assertNull(g.secrets.get(SecretStore.sshPrivateKey(host.id)))
    }

    @Test
    fun `an SSH key or password is needed unless the machine has no authentication`() = runTest {
        val g = TestGraph(backgroundScope)
        val vm = vm(g)
        vm.editSsh { it.copy(host = "10.0.0.7", user = "me") }
        vm.editSsh { it.copy(fingerprint = "SHA256:k") }
        assertFalse(vm.sshDraft.canSave)
        vm.editSsh { it.copy(password = "typed for the other method") }
        assertFalse(vm.sshDraft.canSave)
        vm.saveSsh()
        runCurrent()
        assertTrue(g.settingsRepository.current().sshHosts.isEmpty())
        vm.editSsh { it.copy(privateKey = "KEY") }
        assertTrue(vm.sshDraft.canSave)
    }

    @Test
    fun `saving the identity writes the persona files new chats read`() = runTest {
        val g = TestGraph(backgroundScope)
        val vm = vm(g)
        settle { vm.personaLoaded }
        vm.editAnswers { it.copy(agentName = "Juniper") }
        vm.saveIdentity()
        settle { vm.identitySave.result != null || vm.identitySave.error != null }
        assertTrue("Juniper" in g.home.readPersona(PersonaFile.IDENTITY), g.home.readPersona(PersonaFile.IDENTITY))
        // Reopening onboarding reads the answers back.
        val again = vm(g)
        settle { again.personaLoaded }
        assertEquals("Juniper", again.answers.agentName)
    }

    @Test
    fun `finishing marks onboarding done and starts a first chat only with a model`() = runTest {
        val none = TestGraph(backgroundScope)
        var chat: String? = "unset"
        vm(none).finish(startChat = true) { chat = it }
        settle { chat != "unset" }
        assertNull(chat)
        assertTrue(none.settingsRepository.current().onboardingDone)

        val g = TestGraph(backgroundScope, AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id))
        var started: String? = null
        vm(g).finish(startChat = true) { started = it }
        settle { started != null }
        assertEquals(ScriptedProvider.config.id, g.conversations.get(started!!)?.providerId)
        assertNotNull(g.settingsRepository.current().onboardingDone)
    }

    // ---- Quick start (docs/design/onboarding-quick-start.md)

    private val withModel = AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id)

    @Test
    fun `quick start on a fresh install finishes setup, opens a chat and leaves the skipped steps for later`() = runTest {
        val g = TestGraph(backgroundScope, withModel)
        val vm = vm(g)
        settle { vm.personaLoaded }
        val state = vm.uiState.first { it.providers.isNotEmpty() && it.integrations.isNotEmpty() }
        var landed: String? = "unset"
        vm.quickStart(state) { landed = it }
        settle { landed != "unset" }
        // A chat on the model just set up, with its starters; the setup cards wait on Home, a step back.
        assertEquals(ScriptedProvider.config.id, g.conversations.get(assertNotNull(landed))?.providerId)
        val s = g.settingsRepository.current()
        assertTrue(s.onboardingDone)
        val linuxPossible = state.linux !is dev.locus.core.linux.LinuxStatus.Unavailable && state.linux != dev.locus.core.linux.LinuxStatus.Ready
        assertEquals(SetupItem.entries.filter { it != SetupItem.Linux || linuxPossible }.toSet(), s.setupLater)
    }

    @Test
    fun `quick start leaves out what is already set up`() = runTest {
        val g = TestGraph(backgroundScope, withModel.copy(sshHosts = listOf(dev.locus.core.model.SshHost("h", "box", "10.0.0.2", 22, "me", SshAuth.KEY.id, "SHA256:x"))))
        g.settingsRepository.setIntegrationKey(dev.locus.core.agent.integrations.Integrations.brave.secret, "BSAx9f2Kq7Lm3Np8Rt4Vw6Yz1Ab5Cd0Ef")
        g.home.writePersona(PersonaFile.IDENTITY, "# Identity\nName: Juniper")
        val vm = vm(g)
        settle { vm.personaLoaded }
        val state = vm.uiState.first { s -> s.providers.isNotEmpty() && s.integrations.any { it.second } }
        val items = vm.quickStartItems(state)
        assertFalse(SetupItem.Identity in items)
        assertFalse(SetupItem.Ssh in items)
        assertFalse(SetupItem.Connectors in items)
    }

    @Test
    fun `quick start needs a model`() = runTest {
        val g = TestGraph(backgroundScope)
        val vm = vm(g)
        var landed = false
        vm.quickStart(vm.uiState.value) { landed = true }
        runCurrent()
        assertFalse(landed)
        assertFalse(g.settingsRepository.current().onboardingDone)
        assertTrue(g.settingsRepository.current().setupLater.isEmpty())
    }

    @Test
    fun `the full setup leaves nothing for Home`() = runTest {
        val g = TestGraph(backgroundScope, withModel)
        var started: String? = null
        vm(g).finish(startChat = true) { started = it }
        settle { started != null }
        assertTrue(g.settingsRepository.current().setupLater.isEmpty())
    }

    @Test
    fun `the done step's import row counts the chats imported from it (#324)`() = runTest {
        val g = TestGraph(backgroundScope, withModel)
        val vm = vm(g)
        assertEquals(0, vm.importedChats.first())
        // Locus's own chats don't count.
        g.conversations.appendUserMessage(g.conversations.create(null).id, "hello")
        val export = """[{"title":"Old chat","create_time":1700000000,"update_time":1700000060,"id":"x1","current_node":"a",""" +
            """"mapping":{"u":{"id":"u","parent":null,"message":{"id":"u","author":{"role":"user"},"content":{"content_type":"text","parts":["hi"]}}},""" +
            """"a":{"id":"a","parent":"u","message":{"id":"a","author":{"role":"assistant"},"content":{"content_type":"text","parts":["hello"]}}}}}]"""
        val file = dev.locus.core.data.chatimport.ExportFile("conversations.json", null) { export.byteInputStream() }
        val importer = dev.locus.core.data.chatimport.ChatImporter(g.conversations)
        importer.import(listOf(file), importer.scan(listOf(file)).plan().ids)
        assertEquals(1, vm.importedChats.first { it > 0 })
    }

    @Test
    fun `saving the identity later clears its setup card`() = runTest {
        val g = TestGraph(backgroundScope, withModel.copy(onboardingDone = true, setupLater = setOf(SetupItem.Identity, SetupItem.Ssh)))
        val vm = vm(g)
        settle { vm.personaLoaded }
        vm.saveIdentity()
        settle { vm.identitySave.result != null || vm.identitySave.error != null }
        assertEquals(setOf(SetupItem.Ssh), g.settingsRepository.current().setupLater)
    }

    @Test
    fun `the update check is offered off, and the toggle turns the daily check on and off`() = runTest {
        val g = TestGraph(backgroundScope)
        val model = vm(g)
        assertTrue(model.offerUpdateCheck)
        assertFalse(g.settingsRepository.current().updateCheck)
        model.setUpdateCheck(true)
        settle { g.updateWork.scheduled }
        assertTrue(g.settingsRepository.current().updateCheck)
        model.setUpdateCheck(false)
        settle { !g.updateWork.scheduled }
        assertFalse(g.settingsRepository.current().updateCheck)
    }

    @Test
    fun `setting up Linux asks the install notice first, and installs only once it's accepted`() = runTest {
        val g = TestGraph(backgroundScope)
        val model = vm(g)
        model.setUpLinux()
        settle { model.linuxConsent.asking.value != null }
        // Nothing started: the notice comes before any download.
        assertNull(g.linuxSetup.state.value.operation)

        model.linuxConsent.dismiss()
        assertNull(model.linuxConsent.asking.value)
        assertNull(g.linuxSetup.state.value.operation)

        model.setUpLinux()
        settle { model.linuxConsent.asking.value != null }
        model.linuxConsent.accept()
        settle { g.linuxSetup.state.value.operation != null }
        assertEquals(dev.locus.core.model.LinuxConsent.VERSION, g.settingsRepository.current().linuxConsentVersion)
    }

    @Test
    fun `the Play build doesn't offer the ChatGPT plan on the model step`() = runTest {
        val g = TestGraph(backgroundScope)
        assertTrue(vm(g).presets.any { it.format == ApiFormat.CHATGPT })
        val play = vm(g, store = dev.locus.core.data.store.StoreBuild(chatGptPlanOffered = false))
        assertTrue(play.presets.none { it.format == ApiFormat.CHATGPT })
    }

    @Test
    fun `the Play build never starts a ChatGPT sign-in, even for a ChatGPT draft`() = runTest {
        val g = TestGraph(backgroundScope)
        val play = vm(g, store = dev.locus.core.data.store.StoreBuild(chatGptPlanOffered = false))
        play.pickPreset(ProviderPresets.all.first { it.format == ApiFormat.CHATGPT })
        play.signInChatGpt()
        assertEquals(Job(), play.chatGptSignIn)
    }
}

private const val TELEGRAM_TOKEN = "123456789:AAHabcdefghijklmnopqrstuvwxyz012345"
