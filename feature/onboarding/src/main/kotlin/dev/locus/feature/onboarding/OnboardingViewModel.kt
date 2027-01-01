package dev.locus.feature.onboarding

import dev.locus.core.ui.McpSignInConsent
import dev.locus.core.ui.userText
import dev.locus.core.data.di.IoDispatcher
import androidx.annotation.StringRes
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.AgentHome.PersonaFile
import dev.locus.core.agent.integrations.Integration
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.agent.integrations.EmailConfig
import dev.locus.core.data.agent.HelperModel
import dev.locus.core.data.auth.ChatGptSignIn
import dev.locus.core.data.auth.KeyCheck
import dev.locus.core.data.auth.ProviderAccess
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.LibraryRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.remote.SshService
import dev.locus.core.designsystem.UiText
import dev.locus.core.data.linux.LinuxPackage
import dev.locus.core.data.linux.LinuxSetup
import dev.locus.core.data.linux.LinuxSetupState
import dev.locus.core.data.linux.PackageState
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderNetwork
import dev.locus.core.model.ProviderPreset
import dev.locus.core.model.ProviderPresets
import dev.locus.core.model.AzureForm
import dev.locus.core.model.CloudForm
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.Role
import dev.locus.core.model.SshAuth
import dev.locus.core.model.SshHost
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.SetupItem
import dev.locus.core.data.integrations.TelegramSetup
import dev.locus.core.ui.TelegramActions
import dev.locus.core.ui.integrationRows
import dev.locus.core.ui.ntfyProblem
import dev.locus.core.ui.sshEditorSave
import dev.locus.core.ui.sshSecretReady
import dev.locus.core.ui.toUiText
import dev.locus.core.ui.failureOf
import dev.locus.core.ondevice.ModelState
import dev.locus.core.ondevice.OnDeviceEngines
import dev.locus.core.ondevice.OnDeviceModel
import dev.locus.core.ondevice.OnDeviceModels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID
import javax.inject.Inject

enum class Step(@StringRes val titleRes: Int, val skippable: Boolean) {
    Intro(R.string.onboarding_step_intro, false),
    Privacy(R.string.onboarding_step_privacy, false),
    Provider(R.string.onboarding_step_provider, true),
    Identity(R.string.onboarding_step_identity, true),
    Linux(R.string.onboarding_step_linux, true),
    Ssh(R.string.onboarding_step_ssh, true),
    Connectors(R.string.onboarding_step_connectors, true),
    Test(R.string.onboarding_step_test, true),
    Done(R.string.onboarding_step_done, false),
}

/** What the app already has, read from the repositories. */
data class OnboardingUiState(
    val providers: List<ProviderConfig> = emptyList(),
    val defaultProviderId: String? = null,
    val onDeviceModels: List<Pair<OnDeviceModel, ModelState>> = emptyList(),
    val linux: LinuxStatus = LinuxStatus.NotInstalled,
    val sshHosts: List<SshHost> = emptyList(),
    val integrations: List<Pair<Integration, Boolean>> = emptyList(),
) {
    val defaultProvider: ProviderConfig? get() = providers.firstOrNull { it.id == defaultProviderId } ?: providers.firstOrNull()
}

/**
 * A one-off action's progress: running, a result to show, or an error. Both are [UiText]: our own words,
 * or what the action returned (command output, a fingerprint, an error from the data layer) as it is.
 */
data class Job(val running: Boolean = false, val result: UiText? = null, val error: UiText? = null) {
    companion object {
        val Running = Job(running = true)
    }
}

/** What Locus knows about whether the default model works: only [Connected] is a check that passed. */
enum class ModelCheck { Connected, NotChecked, Rejected }

/** The provider being set up on the model step. */
data class ProviderDraft(
    val preset: ProviderPreset,
    val id: String = UUID.randomUUID().toString(),
    val baseUrl: String = preset.baseUrl,
    val key: String = "",
    val model: String = preset.model,
    val contextWindow: Int? = null,
    /** A ChatGPT draft has finished "Continue with ChatGPT". */
    val signedIn: Boolean = false,
    /** An Azure draft's resource name or endpoint as typed; [baseUrl] is its v1 address once it's one. */
    val endpoint: String = "",
    /** A Claude-on-Bedrock or Vertex draft's region, or project and location; [baseUrl] is its address once they're valid. */
    val cloudForm: CloudForm? = ProviderPresets.editsAsCloud(ProviderConfig("", preset.name, preset.format, preset.baseUrl, preset.model), isNew = true)?.let { CloudForm(it) },
    /** The saved provider a new key is typed for; its other settings stay. */
    val saved: ProviderConfig? = null,
) {
    val onDevice get() = preset.format == ApiFormat.ON_DEVICE
    val signsIn get() = preset.format == ApiFormat.CHATGPT

    /** The Azure OpenAI preset: a resource and a deployment instead of an address and a model id. */
    val azure get() = preset.name == ProviderPresets.AZURE
    val azureForm get() = AzureForm(endpoint, model)

    /**
     * What a person has to bring comes first: the key, or the address of a server that needs none. A provider's own
     * address is filled in, so it stands last. Never by what is typed: a field that moves loses the keyboard.
     */
    val addressFirst get() = (saved == null && preset.baseUrl.isBlank()) || !preset.requiresKey
    private val hasCredential get() = if (signsIn) signedIn else !preset.requiresKey || key.isNotBlank()
    val canSave get() = model.isNotBlank() && (onDevice || baseUrl.isNotBlank()) && hasCredential && (!azure || azureForm.valid) &&
        cloudForm.let { f -> f == null || (f.valid && f.credentialOk(key)) }

    /** Azure's list names models, not the deployments a request needs, so it isn't offered. */
    val canListModels get() = !onDevice && !azure && baseUrl.isNotBlank() && hasCredential

    /** The draft with the Azure fields changed to [form]. */
    fun withAzure(form: AzureForm) = copy(endpoint = form.endpoint, baseUrl = form.baseUrl, model = form.deployment, contextWindow = null)

    /** The draft with the cloud fields changed to [form]. */
    fun withCloud(form: CloudForm) = copy(cloudForm = form, baseUrl = form.baseUrl)

    fun config() = saved?.copy(baseUrl = baseUrl.trim().trimEnd('/'), model = model.trim(), contextWindow = contextWindow) ?: ProviderConfig(
        id = id,
        name = if (onDevice) "On this phone" else preset.name,
        format = preset.format,
        baseUrl = baseUrl.trim().trimEnd('/'),
        model = model.trim(),
        requiresKey = preset.requiresKey,
        contextWindow = contextWindow,
    )

    companion object {
        /** [config] opened again to change its key; null when none of [presets] made it, or it has no key. */
        fun forNewKey(config: ProviderConfig, presets: List<ProviderPreset>): ProviderDraft? {
            val preset = presets.firstOrNull { it.name == config.name && it.format == config.format && it.requiresKey && it.format != ApiFormat.CHATGPT } ?: return null
            val draft = ProviderDraft(preset, config.id, config.baseUrl, model = config.model, contextWindow = config.contextWindow, endpoint = config.baseUrl, saved = config)
            return if (draft.cloudForm == null) draft else draft.withCloud(CloudForm.of(draft.cloudForm.kind, config.baseUrl))
        }
    }
}

/** The machine being added on the SSH step. The key and the password are kept apart, as in Settings. */
data class SshDraft(
    val alias: String = "",
    val host: String = "",
    val port: String = "22",
    val user: String = "",
    val method: SshAuth = SshAuth.KEY,
    val privateKey: String = "",
    val password: String = "",
    val passphrase: String = "",
    val fingerprint: String? = null,
) {
    /** A new machine: needs a key or password unless it logs in without authentication. */
    val canSave get() = user.isNotBlank() && fingerprint != null && sshSecretReady(method, method, isNew = true, privateKey, password)
}

/**
 * First-run setup. Form drafts live here as Compose state (not in a flow) so text fields update
 * synchronously, and survive rotation with the ViewModel; the current step also survives process
 * death through [SavedStateHandle]. API keys are deliberately never put in saved state.
 */
@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val saved: SavedStateHandle,
    private val settings: SettingsRepository,
    private val catalog: ToolCatalog,
    private val models: OnDeviceModels,
    private val engines: OnDeviceEngines,
    private val linuxEnv: LinuxEnvironment,
    private val setup: LinuxSetup,
    private val ssh: SshService,
    private val library: LibraryRepository,
    private val conversations: ConversationRepository,
    private val home: AgentHome,
    private val access: ProviderAccess,
    private val chatGpt: ChatGptSignIn,
    private val helper: HelperModel,
    telegramSetup: TelegramSetup,
    emailSetup: dev.locus.core.data.integrations.EmailSetup,
    reachMeSetup: dev.locus.core.data.integrations.ReachMeSetup,
    private val updates: dev.locus.core.data.updates.Updates,
    /** Where the persona files are read and written: Dispatchers.IO in the app, the test graph's IO in tests. */
    @param:IoDispatcher private val io: CoroutineDispatcher,
    /** Whether this build offers the ChatGPT-plan sign-in (not in the Google Play build). */
    private val store: dev.locus.core.data.store.StoreBuild,
) : ViewModel() {

    /**
     * How many chats were imported from ChatGPT or Claude, for the Done step's import row
     * (docs/design/import-chats.md): the import runs in Settings, and back returns to that step.
     */
    val importedChats: StateFlow<Int> =
        conversations.all.map { list -> list.count { dev.locus.core.model.ImportedChats.isImported(it.id) } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** Whether this build can check GitHub for updates, so the privacy step asks (docs/design/updates.md). */
    val offerUpdateCheck: Boolean get() = updates.availability.canSchedule

    /** The update check's setting; off until the user turns it on. */
    val updateCheck: StateFlow<Boolean> = updates.enabled.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), false)

    fun setUpdateCheck(on: Boolean) {
        viewModelScope.launch { updates.setEnabled(on) }
    }

    /** The Telegram sheet's actions, the same as in Settings → Integrations. */
    val telegram = TelegramActions.of(telegramSetup, viewModelScope)

    /** The Email sheet's actions, the same as in Settings → Integrations. */
    val email = dev.locus.core.ui.EmailActions.of(emailSetup, viewModelScope)

    /** The Gotify and Webhook sheets' actions, the same as in Settings → Integrations. */
    val reachMe = dev.locus.core.ui.ReachMeActions.of(reachMeSetup, viewModelScope)

    val uiState: StateFlow<OnboardingUiState> = combine(
        settings.settings,
        models.states,
        linuxEnv.status,
        settings.integrationKeys,
        telegramSetup.connected,
    ) { s, modelStates, linux, keys, telegramConnected ->
        OnboardingUiState(
            providers = s.providers,
            defaultProviderId = s.defaultProviderId,
            onDeviceModels = models.catalog.map { it to (modelStates[it.id] ?: ModelState.NotDownloaded) },
            linux = linux,
            sshHosts = s.sshHosts,
            // Telegram opens its own sheet (token, then the chat found after messaging the bot), and shows
            // as connected only when what's saved parses.
            integrations = integrationRows(keys, telegramConnected),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), OnboardingUiState())

    // ---- Steps ----------------------------------------------------------------------------------

    var step by mutableStateOf(Step.entries.getOrElse(saved[STEP] ?: 0) { Step.Intro })
        private set

    fun go(to: Step) {
        step = to
        saved[STEP] = to.ordinal
    }

    fun next() = Step.entries.getOrNull(step.ordinal + 1)?.let(::go)

    /** False on the first step, so the caller can leave onboarding instead. */
    fun back(): Boolean = Step.entries.getOrNull(step.ordinal - 1)?.let { go(it); true } ?: false

    // ---- Privacy --------------------------------------------------------------------------------

    var consent by mutableStateOf(saved[CONSENT] ?: false)
        private set

    /** A profile picked on the page. Each pick is one of its own, so writing one never ends a newer one. */
    private class Pick(val profile: PermissionProfile)

    /** The pick that isn't written yet; it survives process death with the step. */
    private var pick by mutableStateOf(saved.get<String>(PROFILE)?.let { name -> PermissionProfile.entries.firstOrNull { it.name == name } }?.let(::Pick))

    /** The profile picked and not written yet: null once it is, and the page then shows what is stored. */
    val profile: PermissionProfile? get() = pick?.profile

    /** What a profile sets: the per-tool permissions, and Auto. */
    private data class Permissions(val policies: Map<String, ToolPolicy>, val auto: Boolean)

    private val AppSettings.permissions get() = Permissions(toolPolicies, reviewerMode == ReviewerMode.AUTO)

    private val PermissionProfile.permissions get() = Permissions(overrides(catalog.registry.all), auto)

    /** The permissions as they are stored, null until they have been read. */
    private var stored by mutableStateOf<Permissions?>(null)

    /** The profile the stored permissions match, or null when they match none (tuned by hand in Settings); a first run has none, which is Balanced (#552). */
    private val matched: PermissionProfile? by derivedStateOf { PermissionProfile.entries.firstOrNull { it.permissions == stored } }

    /** The saved permissions have been read: until then the step shows Balanced, as a first run would. */
    val permissionsLoaded: Boolean get() = stored != null

    /** The saved permissions match no profile: the step offers "Keep my current permissions", selected. */
    val customPermissions: Boolean get() = permissionsLoaded && matched == null

    /** The row shown selected: the user's pick, else the profile in effect; null for "Keep my current permissions". */
    val shownProfile: PermissionProfile? get() = profile ?: if (permissionsLoaded) matched else PermissionProfile.Balanced

    /** A profile is picked over permissions tuned by hand: the step says it replaces them. */
    val replacesCustom: Boolean get() = customPermissions && profile != null

    init {
        viewModelScope.launch { settings.settings.map { it.permissions }.distinctUntilChanged().collect { stored = it } }
        // The model can be changed in Settings meanwhile, too.
        viewModelScope.launch { settings.settings.collect { forgetOldCheck() } }
    }

    fun agree(value: Boolean) {
        consent = value
        saved[CONSENT] = value
    }

    fun pickProfile(value: PermissionProfile) = keepPick(Pick(value))

    /** "Keep my current permissions": no profile is applied. */
    fun keepCurrentPermissions() = keepPick(null)

    private fun keepPick(value: Pick?) {
        pick = value
        saved[PROFILE] = value?.profile?.name
    }

    /**
     * Stores the picked profile when the user moves on from the privacy step. Every pick is written; without one
     * nothing is, so running setup again never resets permissions by itself.
     */
    fun applyProfile() {
        val chosen = pick ?: return
        viewModelScope.launch {
            // The settings' own stream may say so a moment later: the page never shows the old ones in between.
            stored = chosen.profile.permissions.let { settings.setToolPolicies(it.policies, it.auto) }.permissions
            if (pick === chosen) keepPick(null)
        }
    }

    // ---- Model provider -------------------------------------------------------------------------

    val presets = ProviderPresets.offered(store.chatGptPlanOffered)

    var provider by mutableStateOf<ProviderDraft?>(null)
        private set
    var remoteModels by mutableStateOf<List<RemoteModel>>(emptyList())
        private set
    var modelList by mutableStateOf(Job())
        private set
    var providerSave by mutableStateOf(Job())
        private set

    var chatGptSignIn by mutableStateOf(Job())
        private set
    /** Shown once after a first ChatGPT sign-in: requests now use the user's plan. */
    var chatGptWelcome by mutableStateOf(false)
        private set

    fun pickPreset(preset: ProviderPreset?) {
        provider?.takeIf { it.signsIn && it.signedIn }?.let { discardChatGpt(it.id) }
        chatGptSignIn = Job()
        val onDevice = preset?.format == ApiFormat.ON_DEVICE
        provider = preset?.let { ProviderDraft(it, model = if (onDevice) models.catalog.first().id else it.model) }
        remoteModels = emptyList()
        modelList = Job()
        providerSave = Job()
    }

    /** Back to the model step with [config]'s form open and its key to type again; a model without a key opens the list. */
    fun changeKey(config: ProviderConfig?) {
        pickPreset(null)
        provider = config?.let { ProviderDraft.forNewKey(it, presets) }
        go(Step.Provider)
    }

    fun editProvider(change: (ProviderDraft) -> ProviderDraft) {
        provider = provider?.let(change)
        providerSave = Job()
    }

    fun loadModels() {
        val draft = provider?.takeIf { it.canListModels } ?: return
        runJob(modelList, { modelList = it }) {
            val list = settings.listModels(draft.config(), draft.key.trim().takeIf { it.isNotBlank() })
            // The draft may have changed provider while this was loading.
            if (provider?.id == draft.id) remoteModels = list
            if (list.isEmpty()) UiText.Res(R.string.onboarding_provider_no_models) else UiText.Plural(R.plurals.onboarding_provider_models_found, list.size)
        }
    }

    private var chatGptSignInJob: kotlinx.coroutines.Job? = null

    /** "Continue with ChatGPT" for the draft: the browser sign-in, then its models. */
    fun signInChatGpt() {
        // Not in the Play build, whatever the draft (docs/research/google-play.md §5).
        val draft = provider?.takeIf { it.signsIn && store.chatGptPlanOffered } ?: return
        chatGptSignInJob = runJob(chatGptSignIn, { chatGptSignIn = it }) {
            val first = chatGpt.signIn(draft.id)
            if (provider?.id == draft.id) {
                provider = provider?.copy(signedIn = true)
                chatGptWelcome = first
                loadModels()
            }
            chatGpt.email(draft.id)?.let { UiText.Res(R.string.onboarding_provider_signed_in_as, it) } ?: UiText.Res(R.string.onboarding_provider_signed_in)
        }
    }

    /** Stops waiting for the browser sign-in (the user changed their mind there). */
    fun cancelChatGptSignIn() {
        chatGptSignInJob?.cancel()
        chatGptSignInJob = null
    }

    fun dismissChatGptWelcome() {
        chatGptWelcome = false
    }

    /** A sign-in for a draft that was never saved shouldn't linger in the vault. */
    private fun discardChatGpt(id: String) = viewModelScope.launch {
        if (settings.current().providers.none { it.id == id }) runCatching { chatGpt.forget(id) }
    }

    fun downloadModel(id: String) = viewModelScope.launch { models.download(id, settings.current().power.downloadsUnmeteredOnly) }

    /** Goes ahead on mobile data with a download that was waiting for Wi-Fi. */
    fun downloadModelOverAnyNetwork(id: String) = models.downloadOverAnyNetwork(id)

    /** A warning when this phone has less memory than the model is meant for (or is low right now), as data the step words. */
    fun ramWarning(id: String): dev.locus.core.ondevice.RamWarning? {
        if (models.model(id) == null) return null
        return models.ramCheck(id)?.let(dev.locus.core.ondevice.MemoryGate::warningOf)
    }
    fun pauseModel(id: String) = models.cancel(id)

    /** What the last check of the default model said; null while nothing was checked in this visit. */
    var modelCheck by mutableStateOf<ModelCheck?>(null)
        private set

    /** The check under way or done last; an answer to an earlier one is dropped. */
    private var lastCheck: Any? = null

    /** What [lastCheck] asks, or asked. */
    private var checked: Asked? = null

    /** The save whose outcome is shown; one another model has taken the place of says nothing more. */
    private var lastSave: Any? = null

    /** What is known about the default model is over: another one was chosen or saved. Returns the check that may speak from now on. */
    private fun startOver(): Any {
        modelTest = Job()
        modelCheck = null
        checked = null
        return Any().also { lastCheck = it }
    }

    /** The page is in front again: a key replaced in Settings meanwhile hasn't been checked, and nothing else tells. */
    fun returned() {
        viewModelScope.launch { forgetOldCheck() }
    }

    private suspend fun forgetOldCheck() {
        if (checked != null && checked != asked()) startOver()
    }

    /** Saves the draft and makes it the default for new chats. The form closes, unless the key was turned down: then it's there to fix. */
    fun saveProvider() {
        val draft = provider?.takeIf { it.canSave } ?: return
        val save = Any().also { lastSave = it }
        runJob(providerSave, { if (lastSave === save) providerSave = it }, onSuccess = { if (provider?.id == draft.id) provider = null }) {
            settings.saveProvider(draft.config(), draft.key.trim().takeIf { it.isNotBlank() })
            settings.setDefaultProvider(draft.id)
            val check = startOver()
            checked = asked()
            // Quick start can skip the Test step, so the key is checked here, with nothing spent (#553).
            if (draft.onDevice) UiText.Res(R.string.onboarding_provider_saved_default) else keyCheck(draft, check)
        }
    }

    /**
     * The saved draft's key, checked the way Settings → Models checks it (its model list; OpenRouter's key
     * endpoint): a key turned down is an error to fix now; no connection only says it wasn't checked, and so does any
     * other answer, which leaves it to the Test step or the first chat. Claude on Bedrock or Vertex can't be checked for
     * free, and says so rather than look checked (#676). A list without the model proves the key only, so that isn't
     * connected either. [check]: what it learns counts only while no other check has begun.
     */
    private suspend fun keyCheck(draft: ProviderDraft, check: Any): UiText {
        suspend fun learned(what: ModelCheck) { if (lastCheck === check && checked == asked()) modelCheck = what }
        val saved = settings.current().providers.firstOrNull { it.id == draft.id }
        val name = saved?.name.orEmpty()
        val unclear = UiText.Res(R.string.onboarding_provider_saved_unclear, name)
        // Null: it couldn't be reached, or didn't answer in time (a host that takes the connection and hangs).
        val answered = withTimeoutOrNull(KEY_CHECK_TIMEOUT_MS) {
            try {
                askKey(saved, withKey = draft.key.isNotBlank()) { learned(ModelCheck.Connected) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: dev.locus.core.llm.LlmException) {
                if (e.httpStatus == HTTP_UNAUTHORIZED || e.httpStatus == HTTP_FORBIDDEN) {
                    learned(ModelCheck.Rejected)
                    fail(R.string.onboarding_provider_saved_rejected, name)
                }
                unclear
            } catch (_: java.io.IOException) {
                null
            } catch (_: Exception) {
                // Any other answer (a captive portal's page instead of a model list): left to the Test step.
                unclear
            }
        }
        if (modelCheck == null) learned(ModelCheck.NotChecked)
        return answered ?: UiText.Res(R.string.onboarding_provider_saved_unchecked, name)
    }

    /** What the provider's own answer to the key says; [onConnected] when the model is in its list. */
    private suspend fun askKey(saved: ProviderConfig?, withKey: Boolean, onConnected: suspend () -> Unit): UiText = when {
        saved == null || access.checkKey(saved) !is KeyCheck.Listed -> UiText.Res(R.string.onboarding_provider_saved_not_checked, saved?.name.orEmpty())
        lists(saved) -> UiText.Res(R.string.onboarding_provider_saved_default).also { onConnected() }
        else -> UiText.Res(if (withKey) R.string.onboarding_provider_saved_key_works else R.string.onboarding_provider_saved_not_listed, saved.name, saved.model)
    }

    /** Whether [saved]'s provider lists its model, asked as it is saved (it's free): the form's list may be from another address or key. */
    private suspend fun lists(saved: ProviderConfig) = access.listModels(saved, null).any { it.id == saved.model }

    fun useExisting(id: String) = viewModelScope.launch {
        settings.setDefaultProvider(id)
        startOver()
        lastSave = null
        providerSave = Job()
    }

    // ---- Identity -------------------------------------------------------------------------------

    /** The questionnaire's answers. */
    var answers by mutableStateOf(PersonaAnswers())
        private set
    /** False until the existing files and answers are read, so nothing typed early is overwritten. */
    var personaLoaded by mutableStateOf(false)
        private set
    /** True once the persona files (or saved answers) are known to exist, so Quick start doesn't defer them. */
    var hasPersona by mutableStateOf(false)
        private set
    /**
     * Text edited directly, written by the model, or found on disk that the answers wouldn't
     * produce. Null means the files follow the answers.
     */
    var personaOverride by mutableStateOf<PersonaFiles?>(null)
        private set
    var identitySave by mutableStateOf(Job())
        private set
    var personaPolish by mutableStateOf(Job())
        private set

    /** What will be written on save. */
    val personaPreview: PersonaFiles get() = personaOverride ?: PersonaTemplates.generate(answers)

    private val answersFile get() = java.io.File(home.dir, ANSWERS_FILE)

    /**
     * Persona files changed outside Locus and held for review ([AgentHome.personaChanges]), with the
     * changed text. New chats use the version the user saved until they keep or discard the change.
     */
    var personaChanges by mutableStateOf<Map<PersonaFile, String>>(emptyMap())
        private set
    var personaReview by mutableStateOf(Job())
        private set

    init {
        viewModelScope.launch { loadPersona() }
    }

    private suspend fun loadPersona() {
        val (existing, saved, changes) = withContext(io) {
            // First, so a change made outside Locus is held for review before the files are read.
            val changes = runCatching { home.personaChanges() }.getOrDefault(emptyMap())
            val files = PersonaFiles(
                home.readPersona(PersonaFile.IDENTITY),
                home.readPersona(PersonaFile.SOUL),
                home.readPersona(PersonaFile.USER),
                home.readPersona(PersonaFile.AGENTS),
            )
            Triple(files, answersFile.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }?.let(PersonaTemplates::decode), changes)
        }
        personaChanges = changes
        val loaded = saved?.first ?: PersonaTemplates.fromFiles(existing, deviceDefaults())
        answers = loaded
        val hasFiles = PersonaFile.entries.any { existing[it].isNotBlank() }
        personaOverride = existing.takeIf { hasFiles && it.fingerprint() != PersonaTemplates.generate(loaded).fingerprint() }
        hasPersona = hasFiles || saved != null
        personaLoaded = true
    }

    /** The user read a persona change made outside Locus and keeps it: new chats use it. */
    fun keepPersonaChange(file: PersonaFile) {
        runJob(personaReview, { personaReview = it }) {
            withContext(io) { home.keepPersonaChange(file) }
            loadPersona()
            UiText.Res(R.string.onboarding_identity_change_kept, file.fileName)
        }
    }

    /** The user discards a persona change made outside Locus; the saved version stays. */
    fun discardPersonaChange(file: PersonaFile) {
        runJob(personaReview, { personaReview = it }) {
            personaChanges = withContext(io) {
                home.discardPersonaChange(file)
                home.personaChanges()
            }
            UiText.Res(R.string.onboarding_identity_change_discarded, file.fileName)
        }
    }

    fun editAnswers(change: (PersonaAnswers) -> PersonaAnswers) {
        answers = change(answers)
        identitySave = Job()
    }

    /** Sets the text from the advanced editor; null goes back to generating it from the answers. */
    fun setPersonaText(files: PersonaFiles?) {
        personaOverride = files?.takeIf { it.fingerprint() != PersonaTemplates.generate(answers).fingerprint() }
        identitySave = Job()
        personaPolish = Job()
    }

    /** True when there's a cloud model to polish the text with (on-device is too slow for this). */
    fun canPolish(state: OnboardingUiState) = state.defaultProvider?.let { it.format != ApiFormat.ON_DEVICE } == true

    /** Turns the answers into polished files with the user's model; the templates stay on failure. */
    fun polishPersona() {
        val a = answers
        val drafts = PersonaTemplates.generate(a)
        runJob(personaPolish, { personaPolish = it }) {
            val s = settings.current()
            val provider = s.provider(s.defaultProviderId) ?: s.providers.firstOrNull() ?: fail(R.string.onboarding_identity_polish_no_model)
            val reply = helper.complete(provider, PersonaTemplates.polishPrompt(a, drafts), maxOutputTokens = 1_500, timeoutMs = 90_000)
                ?: fail(R.string.onboarding_identity_polish_no_answer)
            val files = PersonaTemplates.parsePolished(reply, a)
                ?: fail(R.string.onboarding_identity_polish_bad_reply)
            personaOverride = files
            UiText.Res(R.string.onboarding_identity_polished)
        }
    }

    /** Writes IDENTITY.md, SOUL.md, USER.md and AGENTS.md, plus the answers; new chats pick them up. */
    fun saveIdentity(then: () -> Unit = {}) {
        val a = answers
        val files = personaPreview
        runJob(identitySave, { identitySave = it }, onSuccess = { then() }) {
            withContext(io) {
                PersonaFile.entries.forEach { home.writePersona(it, files[it]) }
                answersFile.writeText(PersonaTemplates.encode(a, files))
            }
            hasPersona = true
            // Saved here or from Settings → Agent identity: Home's "Name your agent" card goes.
            settings.clearSetup(setOf(SetupItem.Identity))
            UiText.Res(R.string.onboarding_identity_saved)
        }
    }

    private fun deviceDefaults(): PersonaAnswers {
        val locale = java.util.Locale.getDefault()
        return PersonaAnswers(
            timeZone = java.util.TimeZone.getDefault().id,
            location = locale.getDisplayCountry(java.util.Locale.ENGLISH),
            language = locale.getDisplayLanguage(java.util.Locale.ENGLISH),
        )
    }

    // ---- Linux ----------------------------------------------------------------------------------
    // Installing is LinuxSetup's (core/data), shared with the Workspace's Linux card; it runs as a
    // foreground job, so it carries on after setup closes. Only the ticked packages live here.

    /** The packages ticked to install. */
    var packages by mutableStateOf(setOf(LinuxPackage.Python, LinuxPackage.Git))
        private set

    /** Install progress: the current phase and each package's state. */
    val linuxSetup: StateFlow<LinuxSetupState> = setup.state

    fun togglePackage(p: LinuxPackage) {
        if (setup.state.value.packages[p] == PackageState.Installed) return
        packages = if (p in packages) packages - p else packages + p
    }

    /** Checks which offered packages are already installed (`apk info -e`), when Linux is ready. */
    fun refreshPackages() = setup.refreshPackages()

    /** Installs Alpine if needed, then each ticked package that isn't installed yet. */
    fun setUpLinux(withPackages: Boolean = true) {
        val installed = setup.state.value.installedPackages
        val chosen = if (withPackages) packages - installed else emptySet()
        val estimate = dev.locus.core.data.linux.InstallEstimate.of(chosen, linuxInstalled = linuxEnv.status.value == dev.locus.core.linux.LinuxStatus.Ready)
        linuxConsent.run(estimate) { setup.install(chosen) }
    }

    /** The Linux install notice: setting Linux up asks through it first (docs/design/linux-setup.md, "Consent"). */
    val linuxConsent = dev.locus.core.data.linux.LinuxConsentGate<dev.locus.core.data.linux.InstallEstimate>(settings, viewModelScope)

    /** Cancels an install in progress; what it downloaded is deleted. */
    fun cancelLinux() = setup.cancel()

    // ---- Jobs -----------------------------------------------------------------------------------

    /**
     * Runs one action on the main thread's scope: [set] gets Running, then the result or the error.
     * Ignored while [current] is still running, so double taps don't start it twice.
     */
    private fun runJob(
        current: Job,
        set: (Job) -> Unit,
        onSuccess: () -> Unit = {},
        block: suspend () -> UiText?,
    ): kotlinx.coroutines.Job? {
        if (current.running) return null
        set(Job.Running)
        return viewModelScope.launch {
            try {
                set(Job(result = block()))
                onSuccess()
            } catch (e: TimeoutCancellationException) {
                set(Job(error = UiText.Res(R.string.onboarding_job_timed_out)))
            } catch (e: CancellationException) {
                set(Job())
                throw e
            } catch (e: Failure) {
                set(Job(error = e.text))
            } catch (e: Throwable) {
                set(Job(error = e.userText(UiText.Plain(e.toString()))))
            }
        }
    }

    // ---- SSH ------------------------------------------------------------------------------------

    var sshDraft by mutableStateOf(SshDraft())
        private set
    var sshProbe by mutableStateOf(Job())
        private set
    var sshSave by mutableStateOf(Job())
        private set

    fun editSsh(change: (SshDraft) -> SshDraft) {
        val before = sshDraft
        sshDraft = change(before).let { d ->
            // A different address means a different host key: ask again.
            if (d.host != before.host || d.port != before.port) d.copy(fingerprint = null) else d
        }
        if (sshDraft.fingerprint == null) sshProbe = Job()
        sshSave = Job()
    }

    fun probeSsh() {
        val d = sshDraft
        val port = d.port.toIntOrNull() ?: 22
        runJob(sshProbe, { sshProbe = it }) {
            val fp = ssh.probeFingerprint(d.host.trim(), port)
            // Only if the address wasn't changed while connecting.
            if (sshDraft.host == d.host && sshDraft.port == d.port) sshDraft = sshDraft.copy(fingerprint = fp)
            UiText.Plain(fp)
        }
    }

    /** Saves the machine with the fingerprint the user just confirmed. */
    fun saveSsh() {
        val d = sshDraft
        val fp = d.fingerprint ?: return
        val host = SshHost(
            id = UUID.randomUUID().toString(),
            alias = d.alias.trim().ifBlank { d.host.trim() },
            host = d.host.trim(),
            port = d.port.toIntOrNull() ?: 22,
            user = d.user.trim(),
            auth = d.method.id,
            fingerprint = fp,
        )
        if (!d.canSave) return
        val save = sshEditorSave(host, d.privateKey, d.password, d.passphrase)
        runJob(sshSave, { sshSave = it }) {
            settings.saveSshHost(save.host, save.password, save.privateKey, save.passphrase)
            sshDraft = SshDraft()
            sshProbe = Job()
            UiText.Res(R.string.onboarding_added, host.alias)
        }
    }

    // ---- Connectors -----------------------------------------------------------------------------

    var mcpAdd by mutableStateOf(Job())
        private set
    /** The other site a sign-in is about to open, for the user to confirm first. */
    val mcpConsent = McpSignInConsent()
    private var mcpRun: kotlinx.coroutines.Job? = null

    /** Saves [key] (null removes it); [onDone] gets null, or why it wasn't saved. */
    fun setIntegrationKey(integration: Integration, key: String?, onDone: (UiText?) -> Unit = {}) = viewModelScope.launch {
        onDone(failureOf(UiText.Res(R.string.onboarding_connectors_key_save_failed)) { settings.setIntegrationKey(integration.secret, key) })
    }

    /** Forgets the last server's result, so the form opens clean. */
    fun startMcp() {
        if (!mcpAdd.running) mcpAdd = Job()
    }

    /** Without a token, a server that needs sign-in opens the browser to sign in. */
    fun addMcp(name: String, url: String, token: String) {
        runJob(mcpAdd, { mcpAdd = it }) {
            library.addMcpServer(name, url, token.takeIf { it.isNotBlank() }, mcpConsent)
            UiText.Res(R.string.onboarding_added, name.trim())
        }?.let { mcpRun = it }
    }

    /** Stops waiting, e.g. for a browser sign-in the user abandoned. */
    fun cancelMcp() {
        mcpRun?.cancel()
        mcpRun = null
    }

    // ---- Check ----------------------------------------------------------------------------------

    var modelTest by mutableStateOf(Job())
        private set
    var linuxTest by mutableStateOf(Job())
        private set

    /** What a check asks, and with what: an answer says something only about this. */
    private data class Asked(val id: String, val format: ApiFormat, val address: String, val network: ProviderNetwork, val model: String, val key: String?)

    private suspend fun asked(): Asked? = settings.current().run { provider(defaultProviderId) }?.let { Asked(it.id, it.format, it.baseUrl, it.network, it.model, access.apiKey(it.id)) }

    /**
     * One tiny request to the default model, without tools, to prove the key and model work. The answer counts only
     * while that model, its address and its key are still the ones in use.
     */
    fun testModel() {
        if (modelTest.running) return
        val started = System.currentTimeMillis()
        val check = startOver()
        var current = true
        val show = { job: Job -> if (lastCheck === check) modelTest = if (current) job else Job() }
        runJob(modelTest, show, onSuccess = { if (current && lastCheck === check) modelCheck = ModelCheck.Connected }) {
            val asked = asked().also { checked = it }
            try {
                askModel(started)
            } finally {
                current = asked == asked()
            }
        }
    }

    private suspend fun askModel(started: Long): UiText {
        val s = settings.current()
        val provider = s.provider(s.defaultProviderId) ?: fail(R.string.onboarding_test_no_model)
        val model = if (provider.format == ApiFormat.ON_DEVICE) {
            if (!models.isReady(provider.model)) fail(R.string.onboarding_test_model_downloading)
            engines.chatModel(provider.model)
        } else {
            access.problem(provider)?.let { throw Failure(it.text.toUiText()) }
            access.chatModel(provider.copy(maxOutputTokens = 1_000, effort = "low"))
        }
        val message = Message(UUID.randomUUID().toString(), "onboarding", Role.USER, listOf(Part.Text(TEST_PROMPT)), started)
        // On-device models load into memory on first use, which takes a while.
        val reply = withTimeout(if (provider.format == ApiFormat.ON_DEVICE) 180_000 else 60_000) {
            var text = ""
            model.stream(ChatRequest(system = "", messages = listOf(message), tools = emptyList(), oneOff = true)).collect { e ->
                if (e is ChatEvent.Completed) text = e.turn.text
            }
            text.trim().take(200)
        }
        // The reply is shown as the model wrote it, in quotes; "(empty reply)" is ours.
        return UiText.Res(
            R.string.onboarding_test_model_reply,
            dev.locus.core.model.ModelNames.display(provider.model),
            if (reply.isBlank()) UiText.Res(R.string.onboarding_test_empty_reply) else UiText.Plain(reply),
            (System.currentTimeMillis() - started) / 100 / 10.0,
        )
    }

    fun testLinux() {
        runJob(linuxTest, { linuxTest = it }) {
            val r = linuxEnv.run("uname -a && cat /etc/alpine-release", timeoutMs = 30_000)
            if (r.exitCode != 0) {
                r.output.trim().takeIf { it.isNotBlank() }?.let(::error)
                if (r.timedOut) fail(R.string.onboarding_test_linux_timed_out) else fail(R.string.onboarding_test_linux_exited, r.exitCode.toString())
            }
            UiText.Plain(r.output.trim())
        }
    }

    // ---- Finish ---------------------------------------------------------------------------------

    /**
     * Marks onboarding done and, when a model is set up, starts a first chat (after the persona was
     * saved, so its frozen system prompt already has the agent's name). Calls back with its id.
     */
    var finishing by mutableStateOf(false)
        private set

    /**
     * The steps Quick start skips that aren't done yet, in order: identity, Linux (unless it's installed or
     * can't run here), SSH machines and connectors (docs/design/onboarding-quick-start.md).
     */
    fun quickStartItems(state: OnboardingUiState): Set<SetupItem> = buildSet {
        if (!hasPersona) add(SetupItem.Identity)
        if (state.linux != LinuxStatus.Ready && state.linux !is LinuxStatus.Unavailable) add(SetupItem.Linux)
        if (state.sshHosts.isEmpty()) add(SetupItem.Ssh)
        if (state.integrations.none { it.second }) add(SetupItem.Connectors)
    }

    /**
     * Quick start, from the model step: finishes setup now and opens a first chat, whose starters are real
     * tasks. The skipped steps wait on Home as setup cards, one step back.
     */
    fun quickStart(state: OnboardingUiState, onDone: (String?) -> Unit) {
        if (state.providers.isEmpty()) return
        finish(startChat = true, onDone = onDone, deferred = quickStartItems(state))
    }

    fun finish(startChat: Boolean, deferred: Set<SetupItem> = emptySet(), onDone: (String?) -> Unit) {
        if (finishing) return
        finishing = true
        viewModelScope.launch {
            try {
                // Before onboarding is marked done, so Home never shows without its cards.
                if (deferred.isNotEmpty()) settings.deferSetup(deferred)
                settings.setOnboardingDone(true)
                val s = settings.current()
                val chatId = if (startChat && s.providers.isNotEmpty()) runCatching { conversations.create(s.defaultProviderId).id }.getOrNull() else null
                onDone(chatId)
            } finally {
                finishing = false
            }
        }
    }

    /** An action that failed, in our own words. */
    private class Failure(val text: UiText) : Exception()

    private companion object {
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
        private const val KEY_CHECK_TIMEOUT_MS = 15_000L

        fun fail(id: Int, vararg args: Any): Nothing = throw Failure(UiText.Res(id, *args))

        const val STEP = "step"
        const val CONSENT = "consent"
        const val PROFILE = "profile"
        const val ANSWERS_FILE = "persona-answers.properties"
        const val TEST_PROMPT = "This is a connection test from the Locus app. Reply with one short friendly sentence saying you're ready."
    }
}

/**
 * Why [value] can't work as [integration]'s secret, or null when it can (or is empty, or the integration
 * takes a plain key). Saving one that doesn't parse would show Connected while nothing ever works.
 */
internal fun keyProblem(integration: Integration, value: String): UiText? {
    if (value.isBlank()) return null
    return when (integration.id) {
        Integrations.ntfy.id -> ntfyProblem(value)
        // The parser says what's wrong (core's words); ours when it doesn't.
        Integrations.email.id -> runCatching { EmailConfig.parse(value) }.exceptionOrNull()
            ?.let { e -> e.message?.let(UiText::Plain) ?: UiText.Res(R.string.onboarding_connectors_email_problem) }
        else -> null
    }
}
