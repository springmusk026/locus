package dev.locus.core.data.repository

import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.agent.integrations.Ntfy
import androidx.datastore.core.DataStore
import dev.locus.core.data.auth.ChatGptSignIn
import dev.locus.core.data.auth.ProviderAccess
import dev.locus.core.data.auth.testConnection
import dev.locus.core.data.network.NetworkSecretEdits
import dev.locus.core.data.network.ProxyPasswords
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.AppSettings
import dev.locus.core.model.HelperPrompt
import dev.locus.core.model.HelperPrompts
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ModelRefs
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.effectiveModel
import dev.locus.core.model.RememberedApproval
import dev.locus.core.model.SshHost
import dev.locus.core.data.R
import dev.locus.core.linux.EngineInputException
import dev.locus.core.linux.EngineText
import dev.locus.core.model.ToolPolicy
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.di.IoDispatcher
import dev.locus.core.model.AppearanceSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SettingsRepository @Inject constructor(
    private val store: DataStore<AppSettings>,
    private val secrets: SecretStore,
    private val access: ProviderAccess,
    private val chatGpt: ChatGptSignIn,
    @ApplicationScope private val scope: CoroutineScope,
    @IoDispatcher private val io: CoroutineDispatcher,
) {
    val settings: Flow<AppSettings> = store.data

    /** Provider IDs that have their credential saved: an API key, or a ChatGPT sign-in. */
    val providersWithKeys: Flow<Set<String>> = kotlinx.coroutines.flow.flow {
        secrets.names.collect { names ->
            emit(
                names.filter { it.startsWith("provider:") }.map { it.removePrefix("provider:") }.toSet() +
                    names.filter { it.startsWith(SecretStore.CHATGPT_SESSION_PREFIX) }.map { it.removePrefix(SecretStore.CHATGPT_SESSION_PREFIX) },
            )
        }
    }

    /** Provider IDs that have backup API keys saved (names only, never the keys). */
    val providersWithBackupKeys: Flow<Set<String>> = kotlinx.coroutines.flow.flow {
        secrets.names.collect { names ->
            emit(names.filter { it.startsWith(SecretStore.PROVIDER_BACKUP_KEYS_PREFIX) }.map { it.removePrefix(SecretStore.PROVIDER_BACKUP_KEYS_PREFIX) }.toSet())
        }
    }

    /** Which extra-header values and proxy credentials are in the vault (names only). */
    val networkSecrets: Flow<dev.locus.core.data.network.SavedNetworkSecrets> =
        kotlinx.coroutines.flow.flow { secrets.names.collect { emit(dev.locus.core.data.network.SavedNetworkSecrets.from(it)) } }

    suspend fun current(): AppSettings = store.data.first()

    /**
     * [network] carries the vault side of the provider's network settings: new header values and the
     * proxy's credentials. Headers no longer listed, and credentials for a proxy that no longer takes
     * them, are removed from the vault. [backupKeys] is what the user typed in the backup-keys field
     * (keys separated by commas or new lines): null leaves the saved ones, empty removes them.
     *
     * Throws [dev.locus.core.datastore.VaultUnavailableException] with nothing saved when there is a secret to write and
     * the vault is closed; so do the other saves and removals here that write settings and secrets.
     */
    suspend fun saveProvider(provider: ProviderConfig, apiKey: String?, network: NetworkSecretEdits = NetworkSecretEdits(), backupKeys: String? = null) {
        val before = store.data.first()
        val previous = before.providers.firstOrNull { it.id == provider.id }
        // Saved from the editor, where the user sees the address (a ChatGPT sign-in has only one): that confirms it.
        val cleaned = provider.atSignInAddress().copy(network = NetworkSecretEdits.sanitize(provider.network), addressUnconfirmed = false)
        if (apiKey != null || backupKeys != null || network.writesSecrets(previous?.network, cleaned.network)) secrets.requireOpen()
        ProxyPasswords.bind(secrets, before)
        store.updateData { s ->
            val providers = if (s.providers.any { it.id == provider.id }) {
                s.providers.map { if (it.id == provider.id) cleaned else it }
            } else {
                s.providers + cleaned
            }
            // Saved from the editor, which shows the effort: whatever it holds now is the user's (EffortDefaults).
            dev.locus.core.model.EffortDefaults.saved(
                s.copy(providers = providers, defaultProviderId = s.defaultProviderId ?: provider.id),
                previous = s.providers.firstOrNull { it.id == provider.id },
                saved = cleaned,
            )
        }
        // Null leaves an existing key untouched; an empty string removes it.
        if (apiKey != null) secrets.put(SecretStore.providerKey(provider.id), apiKey.trim())
        if (backupKeys != null) {
            secrets.put(SecretStore.providerBackupKeys(provider.id), dev.locus.core.llm.parseApiKeys(backupKeys).joinToString("\n"))
        }
        network.apply(secrets, provider.id, previous?.network, cleaned.network)
    }

    suspend fun deleteProvider(id: String) {
        secrets.requireOpen()
        store.updateData { s ->
            val remaining = s.providers.filterNot { it.id == id }
            s.copy(
                providers = remaining,
                defaultProviderId = s.defaultProviderId.takeUnless { it == id } ?: remaining.firstOrNull()?.id,
                fallbackModels = s.fallbackModels.filterNot { it.providerId == id },
                // The provider's id never comes back, so its favourites and recent models would only linger.
                favoriteModels = s.favoriteModels.filterNot { it.providerId == id },
                recentModels = s.recentModels.filterNot { it.providerId == id },
                effortChosen = s.effortChosen - id,
                pickerModels = s.pickerModels - id,
                voice = if (s.voice.own.providerId == id) s.voice.copy(own = dev.locus.core.model.OwnVoice()) else s.voice,
            )
        }
        secrets.put(SecretStore.providerKey(id), null)
        secrets.put(SecretStore.providerBackupKeys(id), null)
        NetworkSecretEdits.forget(secrets, id)
        chatGpt.forget(id)
    }

    /**
     * The one-tap move to the model's own effort (docs/design/cost.md#effort): [id] sends no effort from now
     * on. Callers keep existing chats on their level first ([ConversationRepository.moveToModelDefaultEffort]).
     */
    suspend fun useModelDefaultEffort(id: String) = store.updateData { dev.locus.core.model.EffortDefaults.useModelDefault(it, id) }

    /** The offer dismissed: [id] keeps its effort, and the offer isn't shown again. */
    suspend fun keepProviderEffort(id: String) = store.updateData { dev.locus.core.model.EffortDefaults.keep(it, id) }

    suspend fun setDefaultProvider(id: String) = store.updateData { it.copy(defaultProviderId = id) }

    /**
     * Keeps a provider the agent drafted (docs/design/provider-drafts.md), replacing a pending draft with the
     * same API type and address. Refused with [IllegalStateException] when [ProviderDraft]s already fill
     * [dev.locus.core.model.ProviderDrafts.MAX_PENDING]. Only [AppSettings.providerDrafts] changes: never
     * the providers, the default, the helper or the backup models.
     */
    suspend fun addProviderDraft(draft: dev.locus.core.model.ProviderDraft): dev.locus.core.model.ProviderDraft {
        store.updateData { s ->
            val same = s.providerDrafts.firstOrNull { it.api == draft.api && it.baseUrl == draft.baseUrl }
            val others = s.providerDrafts.filterNot { it === same }
            check(others.size < dev.locus.core.model.ProviderDrafts.MAX_PENDING) {
                "${others.size} provider drafts already wait for review in Settings → Models and network. Ask the user to approve or discard them first."
            }
            s.copy(providerDrafts = others + draft)
        }
        return draft
    }

    /** Discard in the review sheet. */
    suspend fun discardProviderDraft(id: String) = store.updateData { s -> s.copy(providerDrafts = s.providerDrafts.filterNot { it.id == id }) }

    /**
     * Approve in the review sheet, the only way a draft becomes a provider: [provider] (built from the draft
     * with the user's edits, [dev.locus.core.model.ProviderDrafts.approved]) is saved exactly as the provider
     * editor saves one the user added, its address confirmed and sealed, and the draft goes in the same
     * write. [apiKey], [headerValues] and [fieldValues] go to the vault. False when the draft is gone (discarded, or dropped
     * because the settings were changed outside Locus): nothing is saved then.
     */
    suspend fun approveProviderDraft(
        draftId: String,
        provider: ProviderConfig,
        apiKey: String?,
        headerValues: Map<String, String> = emptyMap(),
        fieldValues: Map<String, String> = emptyMap(),
    ): Boolean {
        val cleaned = provider.copy(network = NetworkSecretEdits.sanitize(provider.network), addressUnconfirmed = false)
        val network = NetworkSecretEdits(headerValues = headerValues, fieldValues = fieldValues)
        // Before the draft goes: with the vault closed it stays, to approve again.
        if (!apiKey.isNullOrBlank() || network.writesSecrets(null, cleaned.network)) secrets.requireOpen()
        var found = false
        store.updateData { s ->
            found = s.providerDrafts.any { it.id == draftId }
            if (!found) return@updateData s
            val providers = s.providers.filterNot { it.id == cleaned.id } + cleaned
            dev.locus.core.model.EffortDefaults.saved(
                s.copy(providers = providers, providerDrafts = s.providerDrafts.filterNot { it.id == draftId }, defaultProviderId = s.defaultProviderId ?: cleaned.id),
                previous = null,
                saved = cleaned,
            )
        }
        if (!found) return false
        if (!apiKey.isNullOrBlank()) secrets.put(SecretStore.providerKey(cleaned.id), apiKey.trim())
        network.apply(secrets, cleaned.id, null, cleaned.network)
        return true
    }

    suspend fun setToolPolicy(toolName: String, policy: ToolPolicy?) = store.updateData {
        it.copy(toolPolicies = if (policy == null) it.toolPolicies - toolName else it.toolPolicies + (toolName to policy))
    }

    /** Sets [tools] to Ask again: undo for [clearAskedTools]. */
    suspend fun askAgain(tools: Set<String>) = store.updateData { it.copy(toolPolicies = it.toolPolicies + tools.associateWith { ToolPolicy.ASK }) }

    /** Every tool the user set to Ask goes back to its default (Auto's "Let Auto decide"); Allow and Deny stay. */
    suspend fun clearAskedTools() = store.updateData { it.copy(toolPolicies = it.toolPolicies.filterValues { p -> p != ToolPolicy.ASK }) }

    /** Replaces every per-tool override at once, e.g. when the user picks a permission profile, and turns Auto on or off with it; [auto] null leaves it. */
    suspend fun setToolPolicies(overrides: Map<String, ToolPolicy>, auto: Boolean? = null) =
        store.updateData { it.copy(toolPolicies = overrides).let { s -> if (auto == null) s else s.withAuto(auto) } }

    /**
     * A project's permissions, sealed with the global ones (see [dev.locus.core.model.PolicySeal]);
     * null or an empty policy removes them.
     */
    suspend fun setProjectPolicy(projectId: String, policy: dev.locus.core.model.ProjectPolicy?) = store.updateData {
        it.copy(projectPolicies = if (policy == null || policy.isEmpty) it.projectPolicies - projectId else it.projectPolicies + (projectId to policy))
    }

    /**
     * Where a project's commands run: one of the user's SSH machines, or null for Linux on the phone
     * (docs/design/remote-execution.md). Sealed with the permissions.
     */
    suspend fun setProjectRemote(projectId: String, remote: dev.locus.core.model.ProjectRemote?) = store.updateData {
        it.copy(projectRemotes = if (remote == null) it.projectRemotes - projectId else it.projectRemotes + (projectId to remote))
    }

    /** Adds, replaces (same id) or with [remove] deletes a custom external agent (docs/design/external-agents.md). Sealed with the permissions. */
    suspend fun putCustomAgent(agent: dev.locus.core.model.CustomAgent, remove: Boolean = false) = store.updateData { s ->
        val others = s.customAgents.filter { it.id != agent.id }
        // An edited agent keeps its place in the list; a new one goes last.
        val kept = if (s.customAgents.any { it.id == agent.id }) s.customAgents.map { if (it.id == agent.id) agent else it } else s.customAgents + agent
        s.copy(customAgents = if (remove) others else kept)
    }

    /**
     * A project's rules (docs/design/rules.md), in the order they run; empty removes them. Only the project's
     * Rules screen calls this: no tool writes rules. Sealed with the permissions.
     */
    suspend fun setProjectRules(projectId: String, rules: List<dev.locus.core.model.ProjectRule>) = store.updateData {
        it.copy(projectRules = if (rules.isEmpty()) it.projectRules - projectId else it.projectRules + (projectId to rules.take(dev.locus.core.model.ProjectRule.MAX_PER_PROJECT)))
    }

    /** Whether [projectId]'s folder is snapshotted before shell commands (docs/design/shell-snapshots.md). */
    suspend fun setShellSnapshots(projectId: String, enabled: Boolean) = store.updateData {
        it.copy(shellSnapshotProjects = if (enabled) it.shellSnapshotProjects + projectId else it.shellSnapshotProjects - projectId)
    }

    /** Whether coding agent [agentId] is told [projectId]'s instructions ([AppSettings.agentInstructions]). Sealed with the permissions. */
    suspend fun setAgentInstructions(projectId: String, agentId: String, on: Boolean) = store.updateData {
        val agents = it.agentInstructions[projectId].orEmpty().let { ids -> if (on) ids + agentId else ids - agentId }
        it.copy(agentInstructions = if (agents.isEmpty()) it.agentInstructions - projectId else it.agentInstructions + (projectId to agents))
    }

    /** No agent is told [projectId]'s instructions any more: it's deleted. */
    suspend fun forgetAgentInstructions(projectId: String) = store.updateData { it.copy(agentInstructions = it.agentInstructions - projectId) }

    /** Which backup models [projectId]'s chats may use ([dev.locus.core.model.BackupRules]); the default removes the entry. */
    suspend fun setProjectBackupUse(projectId: String, use: dev.locus.core.model.BackupUse) = store.updateData {
        it.copy(projectBackupUse = dev.locus.core.model.BackupRules.with(it.projectBackupUse, projectId, use))
    }

    /** Which backup models chat [conversationId] may use, within its project's; the default removes the entry. */
    suspend fun setChatBackupUse(conversationId: String, use: dev.locus.core.model.BackupUse) = store.updateData {
        it.copy(chatBackupUse = dev.locus.core.model.BackupRules.with(it.chatBackupUse, conversationId, use))
    }

    /** Mutes chat [conversationId]'s notifications, or unmutes them ([AppSettings.mutedChats]). */
    suspend fun setChatMuted(conversationId: String, muted: Boolean) = store.updateData {
        it.copy(mutedChats = if (muted) it.mutedChats + conversationId else it.mutedChats - conversationId)
    }

    /** Leaves [key] out of chat [conversationId]'s context, or includes it again ([AppSettings.leftOut]); [lastAt]: when its last message was written. */
    suspend fun setLeftOut(conversationId: String, key: String, out: Boolean, lastAt: Long) = store.updateData { s ->
        val old = s.leftOut[conversationId] ?: dev.locus.core.model.LeftOutMessages()
        val now = old.with(key, out, lastAt)
        if (now == old) s else s.copy(leftOut = s.leftOut + (conversationId to now))
    }

    /** A copy of chat [from] (a branch) leaves out what [from] did; [copies]: each copied message's id by the original's. */
    suspend fun copyLeftOut(from: String, to: String, copies: Map<String, String>) {
        val copied = current().leftOut[from]?.copied(copies)?.takeIf { it.touched.isNotEmpty() } ?: return
        store.updateData { it.copy(leftOut = it.leftOut + (to to copied)) }
    }

    /** A copy of chat [from] (a branch) keeps its backup choice as [to]'s. Nothing is written when [from] has none. */
    suspend fun copyChatBackupUse(from: String, to: String) {
        if (current().chatBackupUse[from] == null) return
        store.updateData { s -> s.chatBackupUse[from]?.let { s.copy(chatBackupUse = s.chatBackupUse + (to to it)) } ?: s }
    }

    /**
     * Before project [projectId] is deleted: each of its chats [chatIds] gets the project's backup choice where that's
     * stricter than its own, in one write, so none is looser once moved out. Nothing is written when the project had none.
     */
    suspend fun keepProjectBackupUse(projectId: String, chatIds: Collection<String>) {
        if (current().projectBackupUse[projectId] == null || chatIds.isEmpty()) return
        store.updateData { s ->
            val use = s.projectBackupUse[projectId] ?: return@updateData s
            s.copy(chatBackupUse = dev.locus.core.model.BackupRules.inherit(s.chatBackupUse, chatIds, use))
        }
    }

    /**
     * Drops the backup choices of chats and projects that are gone ([staleChats], [staleProjects]), at start-up for what a
     * delete left behind. Returns whether anything was dropped; nothing is written otherwise.
     */
    suspend fun dropBackupUse(staleChats: Set<String>, staleProjects: Set<String>): Boolean {
        val s = current()
        if (s.chatBackupUse.keys.none { it in staleChats } && s.projectBackupUse.keys.none { it in staleProjects }) return false
        store.updateData { it.copy(chatBackupUse = it.chatBackupUse - staleChats, projectBackupUse = it.projectBackupUse - staleProjects) }
        return true
    }

    /** Lets other apps ask Locus to start tasks (docs/design/android-bridge.md). */
    suspend fun setAutomationEnabled(enabled: Boolean) = store.updateData { it.copy(automationEnabled = enabled) }

    /**
     * Remembers the user's answer for app [packageName]: true always allow, false never, null ask each time. "Always"
     * is for the app signed by [signer]; null when Android didn't say.
     */
    suspend fun setAutomationCaller(packageName: String, allowed: Boolean?, signer: String? = null) = store.updateData {
        it.copy(
            automationCallers = if (allowed == null) it.automationCallers - packageName else it.automationCallers + (packageName to allowed),
            automationSigners = if (allowed == true && signer != null) it.automationSigners + (packageName to signer) else it.automationSigners - packageName,
        )
    }

    /** Changes the Telegram remote channel's settings (docs/design/telegram-remote.md); sealed with the permissions. */
    suspend fun updateTelegramRemote(transform: (dev.locus.core.model.TelegramRemoteSettings) -> dev.locus.core.model.TelegramRemoteSettings) =
        store.updateData { it.copy(telegramRemote = transform(it.telegramRemote)) }

    /**
     * Keeps [rule] (docs/design/remembered-approvals.md), replacing one with the same tool, scope, chat
     * and project. Expired rules are dropped on the way, and only the newest [RememberedApproval.MAX_RULES] kept.
     */
    suspend fun addRememberedApproval(rule: RememberedApproval, now: Long = System.currentTimeMillis()) = store.updateData { s ->
        val kept = s.rememberedApprovals.filterNot { r ->
            r.expired(now) || (r.tool == rule.tool && r.kind == rule.kind && r.value == rule.value && r.projectId == rule.projectId && r.conversationId == rule.conversationId)
        }
        s.copy(rememberedApprovals = (kept + rule).sortedBy { it.createdAt }.takeLast(RememberedApproval.MAX_RULES))
    }

    /** Revokes one remembered approval (Settings → Permissions → Remembered, or the chat's controls). */
    suspend fun revokeRememberedApproval(id: String) = store.updateData { s ->
        s.copy(rememberedApprovals = s.rememberedApprovals.filterNot { it.id == id })
    }

    /** Drops the rules that went with a deleted chat, or (with [projectId]) a deleted project. */
    suspend fun forgetRememberedApprovals(conversationId: String? = null, projectId: String? = null) = store.updateData { s ->
        s.copy(
            rememberedApprovals = s.rememberedApprovals.filterNot { r ->
                (conversationId != null && r.conversationId == conversationId) || (projectId != null && r.projectId == projectId)
            },
        )
    }

    /**
     * Drops what the settings keep of deleted chats [conversationIds], in one write: their "Allow for this chat"
     * approvals, backup choices, hidden replies, mutes, what was left out of their context, and which of their messages were answered by two models (the picks'
     * tally stays).
     */
    suspend fun forgetChats(conversationIds: Collection<String>) {
        val ids = conversationIds.toSet()
        if (ids.isEmpty()) return
        store.updateData { s ->
            s.copy(
                rememberedApprovals = s.rememberedApprovals.filterNot { it.conversationId in ids },
                chatBackupUse = s.chatBackupUse - ids,
                hiddenReplies = s.hiddenReplies.filterNot { dev.locus.core.model.HiddenReplies.chatOf(it) in ids },
                mutedChats = s.mutedChats - ids,
                leftOut = s.leftOut - ids,
                compareTurns = s.compareTurns.filterNot { it.conversationId in ids },
            )
        }
    }

    /** Settings → Phone: the calendar Locus may change (docs/design/phone-integrations.md). */
    suspend fun setPhone(transform: (dev.locus.core.model.PhoneSettings) -> dev.locus.core.model.PhoneSettings) =
        store.updateData { it.copy(phone = transform(it.phone)) }

    /** Changes the reminder list in one step; returns the list as saved. */
    suspend fun updateReminders(transform: (List<dev.locus.core.model.Reminder>) -> List<dev.locus.core.model.Reminder>): List<dev.locus.core.model.Reminder> =
        store.updateData { it.copy(reminders = transform(it.reminders)) }.reminders

    suspend fun setOnboardingDone(done: Boolean) = store.updateData { it.copy(onboardingDone = done) }

    /** Quick start: these skipped steps come back on Home as setup cards (docs/design/onboarding-quick-start.md). */
    suspend fun deferSetup(items: Set<dev.locus.core.model.SetupItem>) = store.updateData { it.copy(setupLater = it.setupLater + items) }

    /** Home's import card was dismissed, or chats were imported: it goes for good (docs/design/import-chats.md). */
    suspend fun closeImportOffer() = store.updateData { if (it.importOfferClosed) it else it.copy(importOfferClosed = true) }

    /** A deferred step that was set up or dismissed: its Home card goes for good. */
    suspend fun clearSetup(items: Set<dev.locus.core.model.SetupItem>) = store.updateData {
        if (it.setupLater.none { item -> item in items }) it else it.copy(setupLater = it.setupLater - items)
    }

    suspend fun setCustomInstructions(text: String) = store.updateData { it.copy(customInstructions = text) }

    suspend fun setReflectAfterTasks(enabled: Boolean) = store.updateData { it.copy(reflectAfterTasks = enabled) }

    /** Library → Memory → About you → "Pause learning" (docs/design/learning.md). */
    suspend fun setLearningPaused(paused: Boolean) = store.updateData { if (it.learningPaused == paused) it else it.copy(learningPaused = paused) }

    /** Settings → Agent → "Say an AI agent wrote it" (docs/design/ai-marks.md). */
    suspend fun setAiDisclosure(disclosure: dev.locus.core.model.AiDisclosure) =
        store.updateData { it.copy(aiDisclosure = disclosure.copy(name = dev.locus.core.model.AiDisclosure.cleanName(disclosure.name))) }

    /** Settings → Agent → "Ask before saving to memory" (docs/design/memory-approval.md). Sealed with the permissions. */
    suspend fun setMemoryApproval(approval: dev.locus.core.model.MemoryApproval) = store.updateData { it.copy(memoryApproval = approval) }

    /** The helper model: [providerId] and [model], or with no provider, [automatic] (a cheaper model of each chat's provider) or each chat's own. */
    suspend fun setHelperModel(providerId: String?, model: String, automatic: Boolean = false) =
        store.updateData { it.copy(helperProviderId = providerId, helperModel = model.trim(), helperAutomatic = providerId != null || automatic) }

    suspend fun setReviewerMode(mode: dev.locus.core.model.ReviewerMode) = store.updateData { it.copy(reviewerMode = mode, reviewerModeBeforeAuto = dev.locus.core.model.ReviewerMode.OFF) }

    /** Auto on or off (docs/design/auto-mode.md). Off puts the reviewer back to what it was before; every tool set to Ask asks again. */
    suspend fun setAuto(on: Boolean) = store.updateData { it.withAuto(on) }

    private fun AppSettings.withAuto(on: Boolean): AppSettings {
        val auto = dev.locus.core.model.ReviewerMode.AUTO
        return when {
            on == (reviewerMode == auto) -> this
            on -> copy(reviewerMode = auto, reviewerModeBeforeAuto = reviewerMode)
            else -> copy(reviewerMode = reviewerModeBeforeAuto, reviewerModeBeforeAuto = dev.locus.core.model.ReviewerMode.OFF)
        }
    }

    suspend fun setReviewerApprovesOutward(enabled: Boolean) = store.updateData { it.copy(reviewerApprovesOutward = enabled) }

    suspend fun setAutoTitle(enabled: Boolean) = store.updateData { it.copy(autoTitle = enabled) }

    suspend fun setSuggestFollowUps(enabled: Boolean) = store.updateData { it.copy(suggestFollowUps = enabled) }

    /** Whether a background helper's late report continues the chat (see [dev.locus.core.model.AppSettings.subagentReportsContinue]). */
    suspend fun setSubagentReportsContinue(enabled: Boolean) = store.updateData { it.copy(subagentReportsContinue = enabled) }

    /** Whether long chats clear old tool results after a cold-cache gap (see [dev.locus.core.model.AppSettings.clearColdToolResults]). */
    suspend fun setClearColdToolResults(enabled: Boolean) = store.updateData { it.copy(clearColdToolResults = enabled) }

    /** How many steps one scheduled run may take (see [dev.locus.core.model.AppSettings.scheduledMaxSteps]). */
    suspend fun setScheduledMaxSteps(steps: Int) =
        store.updateData { it.copy(scheduledMaxSteps = dev.locus.core.model.ScheduledStepLimit.normalized(steps)) }

    /** How long one helper run may take, in minutes (see [dev.locus.core.model.AppSettings.helperTimeoutMinutes]). */
    suspend fun setHelperTimeoutMinutes(minutes: Int) =
        store.updateData { it.copy(helperTimeoutMinutes = dev.locus.core.model.HelperTimeLimit.normalized(minutes)) }

    /** How long a coding agent works on without the phone, in hours; 0: Off (see [dev.locus.core.model.AppSettings.agentAwayHours]). */
    suspend fun setAgentAwayHours(hours: Int) = store.updateData { it.copy(agentAwayHours = dev.locus.core.model.AgentAwayLimit.normalized(hours)) }

    /** Stars or unstars a model in the model sheet. */
    suspend fun toggleFavoriteModel(ref: ModelRef) = store.updateData { it.copy(favoriteModels = ModelRefs.toggle(it.favoriteModels, ref.normalized())) }

    /** Puts [ref] first in the model sheet's Recent. */
    suspend fun recordRecentModel(ref: ModelRef) = store.updateData { it.copy(recentModels = ModelRefs.pushRecent(it.recentModels, ref.normalized())) }

    /**
     * A message went to [chat]: its model goes first in the model sheet's Recent (docs/design/model-picker.md).
     * Only sends count, not picks. A temporary chat leaves nothing behind, and an agent chat has no model of Locus's.
     */
    suspend fun recordSentModel(chat: dev.locus.core.model.Conversation?) {
        if (chat == null || chat.temporary || chat.external) return
        // The provider the runner sends with: the chat's, else the default (its own was removed).
        val provider = current().provider(chat.providerId) ?: return
        recordRecentModel(ModelRef(provider.id, provider.effectiveModel(chat.modelOverride)))
    }

    /** Drops on-device model [model] from Recent: its file was deleted from the phone. A favourite stays, to come back with the file. */
    suspend fun forgetOnDeviceModel(model: String) = store.updateData { s ->
        val onDevice = s.providers.filter { it.format == dev.locus.core.model.ApiFormat.ON_DEVICE }.mapTo(HashSet()) { it.id }
        s.copy(recentModels = s.recentModels.filterNot { it.providerId in onDevice && it.model == model })
    }

    /**
     * Changes which of [providerId]'s models the model sheet lists ("your models", docs/design/model-picker.md),
     * from what it lists now with the provider's list [listed] (null while not loaded).
     */
    suspend fun changePickerModels(providerId: String, listed: List<String>?, change: dev.locus.core.model.PickerChange) =
        store.updateData { dev.locus.core.model.PickerModels.apply(it, providerId, listed, change) }

    /**
     * Stores [provider]'s first "your models" when its list ([listed]) is long and nothing is stored yet; [extra]
     * are the models chats and projects use. Nothing is written otherwise.
     */
    suspend fun seedPickerModels(provider: ProviderConfig, listed: List<String>, extra: Collection<String>) =
        store.updateData { s -> s.providers.firstOrNull { it.id == provider.id }?.let { dev.locus.core.model.PickerModels.seed(s, it, listed, extra) } ?: s }

    /** The default task budget (see [AppSettings.taskBudget]). */
    suspend fun setTaskBudget(budget: dev.locus.core.model.TaskBudget) = store.updateData { it.copy(taskBudget = budget) }

    /** Whether the models.dev catalogue fills in model details (see [AppSettings.modelCatalog]). */
    /** The default fallback chain: models tried in order when a chat's own model can't answer. */
    suspend fun setFallbackModels(models: List<ModelRef>) = store.updateData { it.copy(fallbackModels = models.map { m -> m.normalized() }.distinct()) }

    suspend fun setModelCatalog(enabled: Boolean) = store.updateData { it.copy(modelCatalog = enabled) }

    /** The daily GitHub update check ([AppSettings.updateCheck]); scheduling follows in [dev.locus.core.data.updates.Updates]. */
    suspend fun setUpdateCheck(enabled: Boolean) = store.updateData { it.copy(updateCheck = enabled) }

    /** Whether the update check also offers pre-releases ([AppSettings.updateBeta]). */
    suspend fun setUpdateBeta(enabled: Boolean) = store.updateData { it.copy(updateBeta = enabled) }

    /** Compare models: remembers that [turn]'s message was answered by two models, for "Keep this one". */
    suspend fun recordCompare(turn: dev.locus.core.model.CompareTurn) =
        store.updateData { it.copy(compareTurns = dev.locus.core.model.ModelCompare.remember(it.compareTurns, turn)) }

    /**
     * Compare models: the user kept [kept]'s answer to [userMessageId]. The pair's tally (Insights → Your picks)
     * counts it; false when that message wasn't a comparison or [kept] isn't one of its models. On the phone only.
     */
    suspend fun keepCompare(conversationId: String, userMessageId: String, kept: ModelRef): Boolean {
        var done = false
        store.updateData { s ->
            val next = dev.locus.core.model.ModelCompare.keep(s.compareTurns, s.modelPicks, conversationId, userMessageId, kept) ?: return@updateData s
            done = true
            s.copy(compareTurns = next.first, modelPicks = next.second)
        }
        return done
    }

    /** The user confirmed a comparison's cost once ([AppSettings.compareConfirmed]). */
    suspend fun setCompareConfirmed() = store.updateData { it.copy(compareConfirmed = true) }

    /** The user confirmed running a plan on another model once ([dev.locus.core.model.AppSettings.planRunConfirmed]). */
    suspend fun setPlanRunConfirmed() = store.updateData { it.copy(planRunConfirmed = true) }

    /** Clears Insights → Your picks. The comparisons stay in their chats. */
    suspend fun clearModelPicks() = store.updateData { it.copy(modelPicks = emptyList(), compareTurns = it.compareTurns.map { t -> t.copy(kept = null) }) }

    /** The temporary-chat explanation was shown ([AppSettings.temporaryChatExplained]). */
    suspend fun setTemporaryChatExplained() = store.updateData { it.copy(temporaryChatExplained = true) }

    /** The user accepted the Linux install notice ([AppSettings.linuxConsentVersion]). */
    suspend fun acceptLinuxConsent(version: Int = dev.locus.core.model.LinuxConsent.VERSION) =
        store.updateData { if (it.linuxConsentVersion >= version) it else it.copy(linuxConsentVersion = version) }

    /** Hides a reply on this phone, or shows it again ([AppSettings.hiddenReplies]). */
    suspend fun setReplyHidden(conversationId: String, replyId: String, hidden: Boolean) = store.updateData {
        val list = if (hidden) dev.locus.core.model.HiddenReplies.hide(it.hiddenReplies, conversationId, replyId)
        else dev.locus.core.model.HiddenReplies.show(it.hiddenReplies, conversationId, replyId)
        if (list == it.hiddenReplies) it else it.copy(hiddenReplies = list)
    }

    /** The external-agent explanation was read ([AppSettings.externalAgentsExplained]). */
    suspend fun setExternalAgentsExplained() = store.updateData { it.copy(externalAgentsExplained = true) }

    /** Settings → Battery & heat. */
    suspend fun setPower(transform: (dev.locus.core.model.PowerSettings) -> dev.locus.core.model.PowerSettings) =
        store.updateData { it.copy(power = transform(it.power)) }

    /** Settings → About & privacy → Lock Locus, and locked chats (docs/design/app-lock.md). */
    suspend fun setAppLock(transform: (dev.locus.core.model.AppLockSettings) -> dev.locus.core.model.AppLockSettings) =
        store.updateData { it.copy(appLock = transform(it.appLock)) }

    /** Settings → Voice (docs/design/voice-mode.md). */
    suspend fun setVoice(transform: (dev.locus.core.model.VoiceSettings) -> dev.locus.core.model.VoiceSettings) =
        store.updateData { it.copy(voice = transform(it.voice)) }

    /**
     * What Locus looks like ([AppSettings.appearance]); every activity's theme follows it as it changes. Held for the
     * whole process, so an activity recreated by a rotation or a locale change draws its first frame in the right theme
     * at once; null only until the store is first read. Read off the main thread (the store's seal checks can be slow),
     * and a store that can't be read gives the defaults rather than an error in the activity collecting it. Started on
     * first use, so a test graph that never asks starts nothing in its scope.
     */
    val appearance: StateFlow<AppearanceSettings?> by lazy {
        appearanceOf(store.data).flowOn(io).stateIn(scope, SharingStarted.Eagerly, null)
    }

    /** Settings → Appearance. */
    suspend fun setAppearance(transform: (dev.locus.core.model.AppearanceSettings) -> dev.locus.core.model.AppearanceSettings) =
        store.updateData { it.copy(appearance = transform(it.appearance)) }

    /**
     * Saves the user's text for a helper prompt; null, blank or the default's text stores null (the
     * default). Text that fails [HelperPrompts.check] is refused and nothing changes.
     */
    suspend fun setHelperPrompt(prompt: HelperPrompt, text: String?): Boolean {
        val stored = HelperPrompts.normalize(prompt, text)
        if (stored != null && !HelperPrompts.check(prompt, stored).ok) return false
        store.updateData { HelperPrompts.withOverride(it, prompt, stored) }
        return true
    }

    private fun ModelRef.normalized() = copy(model = model.trim())

    /** Models the provider offers; [apiKey] null uses the saved key (or the ChatGPT sign-in). */
    suspend fun listModels(config: ProviderConfig, apiKey: String?): List<dev.locus.core.llm.RemoteModel> = access.listModels(config, apiKey)

    /** Checks saved provider [config]'s key without spending anything ([ProviderAccess.checkKey]): how many models it lists, or not checked. */
    suspend fun checkProvider(config: ProviderConfig): dev.locus.core.data.auth.KeyCheck = access.checkKey(config)

    /**
     * Test connection on saved provider [config]: one small paid request with its saved key, checking the key, streaming,
     * usage and tool calls ([dev.locus.core.data.auth.testConnection]).
     */
    suspend fun testConnection(config: ProviderConfig): dev.locus.core.data.auth.ConnectionTestResult = access.testConnection(config)

    /**
     * Whether new chats reach integration [id] through its MCP server when one works ([useMcp]), or keep
     * its built-in tools. Chats that already exist keep the tools they started with.
     */
    suspend fun setUseMcpFor(id: String, useMcp: Boolean) = store.updateData {
        it.copy(builtInOverMcp = if (useMcp) it.builtInOverMcp - id else it.builtInOverMcp + id)
    }

    /** Built-in integrations store their keys under the same names connectors use. */
    suspend fun setIntegrationKey(secret: String, value: String?) = secrets.put(SecretStore.connectorSecret(secret), value?.trim())

    val integrationKeys: Flow<Set<String>> = kotlinx.coroutines.flow.flow {
        secrets.names.collect { names ->
            val keys = names.filter { it.startsWith("connector:") }.map { it.removePrefix("connector:") }.toSet()
            emit(if (ntfyNeedsHttps(keys)) keys - Integrations.ntfy.secret else keys)
        }
    }

    /** A saved ntfy topic Locus sends nothing to until its address is https isn't connected ([Ntfy.needsHttps]). */
    private suspend fun ntfyNeedsHttps(keys: Set<String>): Boolean =
        Integrations.ntfy.secret in keys && secrets.get(SecretStore.connectorSecret(Integrations.ntfy.secret))?.let(Ntfy::needsHttps) == true

    /**
     * Null credential arguments keep what is stored; empty strings remove it. An alias another machine already has
     * (in any case) is refused with [EngineInputException], and nothing is saved.
     */
    suspend fun saveSshHost(host: SshHost, password: String?, privateKey: String?, passphrase: String?) {
        if (password != null || privateKey != null || passphrase != null) secrets.requireOpen()
        store.updateData { s ->
            if (SshHost.aliasTaken(s.sshHosts, host.alias, host.id)) {
                throw EngineInputException(EngineText.Res(R.string.data_ssh_alias_taken, host.alias.trim()), "Another SSH machine is already called ${host.alias.trim()}.")
            }
            s.copy(sshHosts = s.sshHosts.filterNot { it.id == host.id } + host)
        }
        password?.let { secrets.put(SecretStore.sshPassword(host.id), it) }
        privateKey?.let { secrets.put(SecretStore.sshPrivateKey(host.id), it) }
        passphrase?.let { secrets.put(SecretStore.sshPassphrase(host.id), it) }
    }

    suspend fun deleteSshHost(id: String) {
        secrets.requireOpen()
        store.updateData { s -> s.copy(sshHosts = s.sshHosts.filterNot { it.id == id }) }
        listOf(SecretStore.sshPassword(id), SecretStore.sshPrivateKey(id), SecretStore.sshPassphrase(id)).forEach { secrets.put(it, null) }
    }

    suspend fun sshCredentials(id: String) = Triple(
        secrets.get(SecretStore.sshPassword(id)),
        secrets.get(SecretStore.sshPrivateKey(id)),
        secrets.get(SecretStore.sshPassphrase(id)),
    )
}

/** The appearance in [settings], once per change; the defaults when the settings can't be read. */
internal fun appearanceOf(settings: Flow<AppSettings>): Flow<AppearanceSettings> =
    settings.map { it.appearance }.distinctUntilChanged().catch { emit(AppearanceSettings()) }
