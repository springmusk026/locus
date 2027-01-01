package dev.locus.feature.onboarding

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.datastore.SecretStore
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.designsystem.UiText
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderPresets
import dev.locus.core.model.ToolPolicy
import dev.locus.core.ondevice.ModelState
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What setup shows is what is stored: the permission profile, and what a check said about the model it asked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1000dp-mdpi")
class OnboardingChoicesTest {

    @get:Rule val main = MainDispatcherRule()
    @get:Rule val compose = createEmptyComposeRule()

    private val scope = CoroutineScope(SupervisorJob())
    private var scenario: ActivityScenario<ComponentActivity>? = null

    @After
    fun tearDown() {
        scenario?.close()
        scope.cancel()
    }

    private fun vm(g: TestGraph, saved: SavedStateHandle = SavedStateHandle()) = main.own(
        OnboardingViewModel(
            saved, g.settingsRepository, g.tools, g.onDeviceModels, g.onDevice, g.linux, g.linuxSetup, g.ssh, g.library, g.conversations, g.home, g.access,
            g.chatGpt, g.helper, g.telegram, g.email, g.reachMe, g.updates(), g.io, dev.locus.core.data.store.StoreBuild(),
        ),
    )

    private fun wait(what: String, done: () -> Boolean) = compose.waitUntil(what, WAIT_MILLIS, done)

    private fun stored(g: TestGraph) = g.settingsStore.value.toolPolicies

    private fun auto(g: TestGraph) = g.settingsStore.value.reviewerMode == dev.locus.core.model.ReviewerMode.AUTO

    private fun PermissionProfile.rules(g: TestGraph) = overrides(g.tools.registry.all)

    // ---- The permission profile -----------------------------------------------------------------

    /** Picks [profile] on the privacy page and moves on, as Continue does. */
    private fun OnboardingViewModel.choose(profile: PermissionProfile, g: TestGraph, after: String) {
        go(Step.Privacy)
        pickProfile(profile)
        assertEquals(profile, shownProfile, "$after: the pick shows")
        applyProfile()
        next()
        wait("$after: $profile is stored") { stored(g) == profile.rules(g) && auto(g) == (profile == PermissionProfile.Autonomous) }
        wait("$after: $profile is shown") { shownProfile == profile && !customPermissions }
    }

    @Test
    fun `every profile picked after any other is stored and shown, also when the app was closed in between`() {
        for (killed in listOf(false, true)) for (first in PermissionProfile.entries) for (second in PermissionProfile.entries) {
            val after = "$first then $second" + if (killed) ", closed in between" else ""
            val g = TestGraph(scope)
            val saved = SavedStateHandle()
            var vm = vm(g, saved)
            fun restart() { if (killed) vm = vm(g, saved) }
            wait("read") { vm.permissionsLoaded }
            vm.choose(first, g, after)
            restart()
            wait("$after: read again") { vm.permissionsLoaded }
            assertTrue(vm.back())
            assertEquals(first, vm.shownProfile, "$after: back on the page")
            vm.choose(second, g, after)
            restart()
            wait("$after: read at the end") { vm.permissionsLoaded }
            assertEquals(second, vm.shownProfile, after)
            assertEquals(second.rules(g), stored(g), after)
            assertEquals(second == PermissionProfile.Autonomous, auto(g), "$after: Auto")
        }
    }

    @Test
    fun `a pick made just before the app was closed is still picked, and stored once the page is left`() {
        val g = TestGraph(scope)
        val saved = SavedStateHandle()
        vm(g, saved).run { go(Step.Privacy); pickProfile(PermissionProfile.Careful) }
        val again = vm(g, saved)
        wait("read") { again.permissionsLoaded }
        assertEquals(PermissionProfile.Careful, again.shownProfile)
        assertTrue(stored(g).isEmpty())
        again.applyProfile()
        wait("stored") { stored(g) == PermissionProfile.Careful.rules(g) }
    }

    @Test
    fun `picks made faster than they are written end with the last one`() {
        val g = TestGraph(scope)
        val vm = vm(g)
        wait("read") { vm.permissionsLoaded }
        listOf(PermissionProfile.Autonomous, PermissionProfile.Careful, PermissionProfile.Autonomous, PermissionProfile.Balanced).forEach { vm.pickProfile(it); vm.applyProfile() }
        assertEquals(PermissionProfile.Balanced, vm.shownProfile)
        compose.waitForIdle()
        wait("stored") { stored(g) == PermissionProfile.Balanced.rules(g) }
        assertEquals(PermissionProfile.Balanced, vm.shownProfile)
    }

    @Test
    fun `permissions changed in Settings meanwhile are what the page shows`() {
        val g = TestGraph(scope)
        val vm = vm(g)
        wait("read") { vm.permissionsLoaded }
        vm.choose(PermissionProfile.Autonomous, g, "first")
        runBlocking { g.settingsRepository.setToolPolicies(mapOf("memory_save" to ToolPolicy.ASK)) }
        wait("own rules") { vm.customPermissions }
        assertNull(vm.shownProfile)
        // Moving on without a pick leaves them alone.
        vm.applyProfile()
        assertEquals(mapOf("memory_save" to ToolPolicy.ASK), stored(g))
        vm.choose(PermissionProfile.Autonomous, g, "over own rules")
    }

    @Test
    fun `on the page itself, turned in between, Autonomous then back then Balanced stores Balanced`() {
        val g = TestGraph(scope)
        val vm = vm(g).apply { go(Step.Privacy); agree(true) }
        shadowOf(ApplicationProvider.getApplicationContext<Context>().packageManager)
            .addActivityIfNotPresent(ComponentName(ApplicationProvider.getApplicationContext<Context>(), ComponentActivity::class.java))
        fun ComponentActivity.show() = setContent { LocusTheme(darkTheme = false) { OnboardingRoute(onFinish = {}, onExit = {}, viewModel = vm) } }
        val host = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.show() }.also { scenario = it }
        fun turn() { host.recreate(); host.onActivity { it.show() }; compose.waitForIdle() }
        fun pick(profile: String) {
            compose.onNodeWithText("Change").performClick()
            compose.onNodeWithText(profile).performScrollTo().performClick()
            compose.onNodeWithText("Done").performClick()
            compose.waitForIdle()
            turn()
            compose.onNodeWithText(profile).assertExists()
            compose.onNodeWithText("Continue").performClick()
        }
        pick("Autonomous")
        wait("Autonomous") { stored(g) == PermissionProfile.Autonomous.rules(g) }
        host.onActivity { vm.back() }
        turn()
        pick("Balanced")
        wait("Balanced") { stored(g) == PermissionProfile.Balanced.rules(g) }
    }

    // ---- What a check says, and about which model -----------------------------------------------

    private val slow = ScriptedProvider.config
    private val other = ScriptedProvider.config.copy(id = "other", name = "Other", baseUrl = "https://other.test/v1")

    /** A graph whose first model answers a test only once [gate] opens; the other one never does. */
    private fun slowModel(gate: CompletableDeferred<Unit>): TestGraph {
        val g = TestGraph(scope, AppSettings(providers = listOf(slow, other), defaultProviderId = slow.id))
        g.http = { request ->
            if (request.url.host == "llm.test") gate.await() else CompletableDeferred<Unit>().await()
            respond(ScriptedProvider.text("Ready"), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
        }
        return g
    }

    @Test
    fun `the answer of the model chosen before says nothing about the one chosen since`() {
        val gate = CompletableDeferred<Unit>()
        val g = slowModel(gate)
        val vm = vm(g)
        vm.testModel()
        wait("asked") { g.requests.size == 1 }
        vm.useExisting(other.id)
        wait("switched") { g.settingsStore.value.defaultProviderId == other.id && !vm.modelTest.running }
        // The new model's own check is under way when the old one's answer comes.
        vm.testModel()
        wait("asked the other") { g.requests.size == 2 }
        gate.complete(Unit)
        assertFailsWith<ComposeTimeoutException>("the new model hasn't answered") {
            compose.waitUntil(QUIET_MILLIS) { !vm.modelTest.running || vm.modelCheck != null }
        }
    }

    @Test
    fun `an answer doesn't count once the key, the address or the model it was asked with has changed`() {
        val changes = mapOf<String, suspend (TestGraph) -> Unit>(
            "key" to { it.secrets.put(SecretStore.providerKey(slow.id), "another-key") },
            "address" to { it.settingsRepository.saveProvider(slow.copy(baseUrl = "https://moved.test/v1"), null) },
            "model" to { it.settingsRepository.saveProvider(slow.copy(model = "another-model"), null) },
        )
        changes.forEach { (what, change) ->
            val gate = CompletableDeferred<Unit>()
            val g = slowModel(gate)
            val vm = vm(g)
            vm.testModel()
            wait("asked") { g.requests.size == 1 }
            runBlocking { change(g) }
            gate.complete(Unit)
            wait("the answer is in") { !vm.modelTest.running }
            assertNull(vm.modelCheck, what)
            assertNull(vm.modelTest.result, what)
        }
    }

    @Test
    fun `a key that works with a model that isn't listed isn't called connected`() {
        val g = TestGraph(scope)
        g.http = { respond("""{"data":[{"id":"claude-a","type":"model"}],"has_more":false}""", HttpStatusCode.OK) }
        val vm = vm(g)
        vm.pickPreset(ProviderPresets.all.first { it.format == ApiFormat.ANTHROPIC_MESSAGES })
        vm.editProvider { it.copy(key = "sk-ant-1", model = "claude-typo") }
        vm.saveProvider()
        wait("saved") { !vm.providerSave.running && vm.providerSave != Job() }
        assertEquals(ModelCheck.NotChecked, vm.modelCheck)
        assertEquals(UiText.Res(R.string.onboarding_provider_saved_key_works, "Anthropic", "claude-typo"), vm.providerSave.result)
    }

    @Test
    fun `a model changed in Settings after its check isn't called connected`() {
        val gate = CompletableDeferred(Unit)
        val g = slowModel(gate)
        val vm = vm(g)
        vm.testModel()
        wait("connected") { vm.modelCheck == ModelCheck.Connected }
        // Something else that is saved leaves the check as it is.
        runBlocking { g.settingsRepository.setToolPolicies(mapOf("memory_save" to ToolPolicy.ASK)) }
        assertEquals(ModelCheck.Connected, vm.modelCheck)
        runBlocking { g.settingsRepository.setDefaultProvider(other.id) }
        wait("not checked") { vm.modelCheck == null && vm.modelTest == Job() }
    }

    /** Each address and key has a model of its own: `one.test` lists model-one, or model-two for the key "second"; `two.test` lists model-two. */
    private fun modelLists(before: suspend (host: String) -> Unit = {}) = TestGraph(scope).apply {
        http = { request ->
            before(request.url.host)
            val first = request.url.host == "one.test" && request.headers[HttpHeaders.Authorization] != "Bearer second"
            respond("""{"data":[{"id":"${if (first) "model-one" else "model-two"}"}]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
    }

    private fun OnboardingViewModel.fill(name: String, model: String = "model-one") {
        pickPreset(ProviderPresets.all.first { it.name == name })
        editProvider { it.copy(baseUrl = "https://one.test/v1", key = "first", model = model) }
    }

    /** Saves the form; whether it then says Connected. */
    private fun OnboardingViewModel.connects(): Boolean {
        saveProvider()
        wait("saved") { !providerSave.running && providerSave != Job() }
        return modelCheck == ModelCheck.Connected
    }

    @Test
    fun `a list loaded with another address, key or provider doesn't make a model connected`() {
        val edits = mapOf<String, (OnboardingViewModel) -> Unit>(
            "address" to { vm -> vm.editProvider { it.copy(baseUrl = "https://two.test/v1") } },
            "key" to { vm -> vm.editProvider { it.copy(key = "second") } },
            "provider" to { vm -> vm.fill("Groq"); vm.editProvider { it.copy(baseUrl = "https://two.test/v1") } },
        )
        edits.forEach { (what, edit) ->
            val vm = vm(modelLists())
            vm.fill("OpenAI")
            vm.loadModels()
            wait("listed") { vm.remoteModels.map { it.id } == listOf("model-one") }
            edit(vm)
            assertFalse(vm.connects(), what)
            // The model that is listed there is connected.
            assertTrue(vm(modelLists()).run { fill("OpenAI"); connects() }, what)
        }
    }

    @Test
    fun `a list that comes after the address was changed doesn't make a model connected`() {
        val gate = CompletableDeferred<Unit>()
        val g = modelLists { host -> if (host == "one.test") gate.await() }
        val vm = vm(g)
        vm.fill("OpenAI")
        vm.loadModels()
        wait("asked") { g.requests.size == 1 }
        vm.editProvider { it.copy(baseUrl = "https://two.test/v1") }
        gate.complete(Unit)
        wait("answered") { !vm.modelList.running }
        assertFalse(vm.connects())
    }

    @Test
    fun `a key replaced in Settings after its check isn't called connected on the way back`() {
        val g = slowModel(CompletableDeferred(Unit))
        val vm = vm(g).apply { go(Step.Test) }
        vm.testModel()
        wait("connected") { vm.modelCheck == ModelCheck.Connected }
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        val host = ActivityScenario.launch(ComponentActivity::class.java).onActivity { a ->
            a.setContent { LocusTheme(darkTheme = false) { OnboardingRoute(onFinish = {}, onExit = {}, viewModel = vm) } }
        }.also { scenario = it }
        fun leaveAndReturn() { host.moveToState(Lifecycle.State.CREATED); host.moveToState(Lifecycle.State.RESUMED); compose.waitForIdle() }
        leaveAndReturn()
        assertEquals(ModelCheck.Connected, vm.modelCheck)
        runBlocking { g.secrets.put(SecretStore.providerKey(slow.id), "another-key") }
        leaveAndReturn()
        wait("not checked") { vm.modelCheck == null && vm.modelTest == Job() }
    }

    private val onPhone = ProviderConfig("phone", "On this phone", ApiFormat.ON_DEVICE, "", "gemma-4-e2b", requiresKey = false)

    @Test
    fun `a model still downloading can be tested again, and is once it's there`() {
        val g = TestGraph(scope, AppSettings(providers = listOf(onPhone), defaultProviderId = onPhone.id))
        val vm = vm(g)
        val model = g.onDeviceModels.catalog.first { it.id == onPhone.model }
        fun state(download: ModelState) = OnboardingUiState(providers = listOf(onPhone), defaultProviderId = onPhone.id, onDeviceModels = listOf(model to download))
        var shown by mutableStateOf(state(ModelState.Downloading(1, 2)))
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { a ->
            a.setContent { LocusTheme(darkTheme = false) { androidx.compose.foundation.layout.Column { TestStep(shown, vm) } } }
        }
        val waiting = UiText.Res(R.string.onboarding_test_model_downloading)
        wait("downloading") { vm.modelTest.error == waiting }
        val first = vm.modelTest
        compose.onNodeWithText(context.getString(R.string.onboarding_test_again)).performClick()
        wait("asked again") { vm.modelTest !== first && !vm.modelTest.running }
        val second = vm.modelTest
        compose.runOnIdle { shown = state(ModelState.Downloading(2, 2)) }
        compose.waitForIdle()
        assertEquals(second, vm.modelTest)
        compose.runOnIdle { shown = state(ModelState.Ready) }
        compose.waitForIdle()
        wait("asked once it was there") { vm.modelTest !== second }
        assertNotSame(second, vm.modelTest)
        assertFalse(vm.modelCheck == ModelCheck.Connected)
    }

    private companion object {
        const val WAIT_MILLIS = 10_000L

        /** Long enough for an answer that is let in to arrive. */
        const val QUIET_MILLIS = 1_500L
    }
}
