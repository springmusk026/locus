package dev.locus.core.data.fix

import android.content.res.Resources
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.data.R
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.acp.ExternalChatInfo
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.updates.UpdateBuild
import dev.locus.core.datastore.SecretStore
import dev.locus.core.datastore.VaultState
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.model.FixRequest
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** The coding agent "Fix with …" would open: one on the phone, installed and signed in. */
data class FixTarget(val agentId: String, val name: String)

/**
 * A chat "Fix with …" made, with [draft] already its unsent text: open [chatId]. [agent] null: Locus's own chat;
 * [wanted] the agent that was asked for, so a chat that stayed Locus's although an agent was wanted can say so.
 */
data class FixOpened(val chatId: String, val draft: String, val agent: FixTarget?, val wanted: FixTarget? = null)

/**
 * "Fix with a coding agent" (docs/design/fix-with-agent.md): from a failure in Locus's Linux or tooling, a new chat
 * with a scrubbed draft about it, never sent. With the coding agent the user used last when it's on the phone,
 * installed and signed in, else Locus's own chat; the chat can switch either way before anything is sent
 * ("Use Locus instead", or the model sheet's Coding agents).
 */
@Singleton
class FixWithAgent internal constructor(
    private val agents: ExternalAgents,
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    /** The vault's values to scrub; null when the vault can't be read (locked, or its key is gone). */
    private val vaultValues: suspend () -> Collection<String>?,
    private val linux: LinuxEnvironment,
    private val drafts: ChatDrafts,
    private val build: UpdateBuild,
    private val platform: () -> Platform,
) {
    @Inject constructor(
        agents: ExternalAgents,
        conversations: ConversationRepository,
        settings: SettingsRepository,
        secrets: SecretStore,
        linux: LinuxEnvironment,
        drafts: ChatDrafts,
        build: UpdateBuild,
    ) : this(agents, conversations, settings, { readVault(secrets) }, linux, drafts, build, Platform::current)

    /** The phone's CPU and Android version for the draft. */
    data class Platform(val arch: String?, val android: String?) {
        companion object {
            fun current() = Platform(archOf(android.os.Build.SUPPORTED_ABIS.firstOrNull()), android.os.Build.VERSION.RELEASE)
        }
    }

    /** Who a fix would go to now; null: Locus. For the action's label. */
    val target: Flow<FixTarget?> = combine(agents.agents, agents.statuses, agents.chats) { specs, statuses, chats ->
        choose(specs, statuses, chats)
    }.distinctUntilChanged()

    /** Looks again which agents are installed and signed in, at most once a minute. */
    fun refresh() = agents.refreshIfStale()

    /**
     * A new chat for [request] with its draft kept as the chat's unsent text ([ChatDrafts], as if the user had typed
     * it), in the agent [target] picks when that agent takes the chat, else in Locus's chat. Nothing is sent and
     * nothing runs: the caller only opens the chat. A failure of Linux itself always goes to Locus ([LOCUS_ONLY]): an
     * agent runs in that Linux.
     */
    suspend fun open(request: FixRequest, words: FixDraft.Words = FixDraft.Words()): FixOpened =
        open(request, words, if (request.kind in LOCUS_ONLY || !linux.isInstalled) null else target.first())

    internal suspend fun open(request: FixRequest, words: FixDraft.Words, agent: FixTarget?): FixOpened {
        val draft = draft(request, words)
        val chat = conversations.create(settings.current().defaultProviderId)
        val adopted = agent != null &&
            runCatchingCancellable { agents.adopt(chat.id, agent.agentId, hostId = null) }.getOrNull() == ConversationRepository.Adoption.ADOPTED
        // The chat's own draft, not the route's: both chats read it, and "Use Locus instead" carries the user's edits.
        drafts.set(chat.id, draft)
        return FixOpened(chat.id, draft, agent.takeIf { adopted }, wanted = agent)
    }

    /**
     * [request]'s draft: its log (or the service's), the environment, all scrubbed of the vault's values and credential
     * shapes. Raw program output (a service's log, a server's stderr) is left out when the vault can't be read: a value
     * from it may be in there and nothing could find it.
     */
    internal suspend fun draft(request: FixRequest, words: FixDraft.Words): String {
        val vault = vaultValues()
        val raw = request.kind == FixRequest.Kind.SERVICE || request.kind == FixRequest.Kind.MCP_SERVER
        val log = when {
            vault == null && raw -> null
            request.log.isNotBlank() -> request.log
            else -> request.serviceId?.let { serviceLog(it) }.orEmpty()
        }
        val scrubber = SecretScrubber(vault.orEmpty())
        // Values handed to Linux programs still running (local MCP servers' keys), then the vault's and every credential shape.
        val scrub: (String) -> String = { scrubber.scrub(linux.redactor.scrub(it)) }
        val p = platform()
        val packages = request.agentId?.let { id -> AgentCatalog.builtIn.firstOrNull { it.id == id } }?.phoneInstall.orEmpty().mapNotNull { it.subject }
        val env = FixDraft.Env(
            alpine = linux.version.takeIf { linux.isInstalled },
            arch = p.arch,
            android = p.android,
            locus = build.versionName.takeIf { it.isNotBlank() },
            agentPackages = packages,
        )
        return FixDraft.build(request.copy(log = log.orEmpty()), env, scrub, words, withheld = log == null)
    }

    /**
     * The end of service [id]'s log. Linux cuts it by characters, mid-line, before its own scrub: when the log is
     * longer than what was read, the first (cut) line goes, so no half of a secret is left that no scrub can find.
     */
    private suspend fun serviceLog(id: String): String = withContext(Dispatchers.IO) {
        val text = runCatchingCancellable { linux.serviceLog(id, SERVICE_LOG_CHARS) }.getOrNull().orEmpty()
        val longer = runCatchingCancellable { linux.serviceLog(id, SERVICE_LOG_CHARS + 1) }.getOrNull().orEmpty()
        if (longer != text) text.substringAfter('\n', "") else text
    }

    companion object {
        /** Failures that always go to Locus's chat: Linux itself, where a coding agent would run. */
        val LOCUS_ONLY: Set<FixRequest.Kind> = setOf(FixRequest.Kind.LINUX_SETUP)

        /** Characters of a service's log read for the draft, before the draft's own cut. */
        private const val SERVICE_LOG_CHARS = 8_000

        /** The vault's values, or null when it can't be read. */
        private suspend fun readVault(secrets: SecretStore): Collection<String>? =
            if (runCatchingCancellable { secrets.openVault() }.getOrNull() == VaultState.Ready) {
                runCatchingCancellable { secrets.valuesForScrubbing() }.getOrNull()
            } else {
                null
            }

        /** Agents that can take a chat on the phone now. */
        private val READY = setOf(AgentPhoneStatus.READY, AgentPhoneStatus.READY_NO_SIGN_IN, AgentPhoneStatus.RUNNING)

        /**
         * The agent of the newest chat on the phone whose agent is ready; else the first ready agent in [specs]' order;
         * else null (Locus). An agent only on a computer over SSH isn't picked: the failure is in the phone's Linux.
         */
        fun choose(specs: List<ExternalAgentSpec>, statuses: Map<String, AgentPhoneStatus>, chats: List<ExternalChatInfo>): FixTarget? {
            val ready = specs.filter { it.runsOnPhone && statuses[it.id] in READY }
            if (ready.isEmpty()) return null
            val last = chats.filter { it.hostId == null }.sortedByDescending { it.updatedAt }
                .firstNotNullOfOrNull { chat -> ready.firstOrNull { it.id == chat.agentId } }
            // Else a signed-in agent before one running on its free models only.
            val spec = last ?: ready.firstOrNull { statuses[it.id] != AgentPhoneStatus.READY_NO_SIGN_IN } ?: ready.first()
            return FixTarget(spec.id, spec.name)
        }

        /** Android's ABI name as Linux's `uname -m` says it. */
        fun archOf(abi: String?): String? = when (abi) {
            null -> null
            "arm64-v8a" -> "aarch64"
            "armeabi-v7a" -> "armv7"
            "x86" -> "x86"
            else -> abi
        }

        /** The draft's words in the app's language. */
        fun words(r: Resources) = FixDraft.Words(
            intro = r.getString(R.string.data_fix_intro),
            what = r.getString(R.string.data_fix_what),
            command = r.getString(R.string.data_fix_command),
            exitCode = r.getString(R.string.data_fix_exit_code),
            output = r.getString(R.string.data_fix_output),
            noOutput = r.getString(R.string.data_fix_no_output),
            environment = r.getString(R.string.data_fix_environment),
            packages = r.getString(R.string.data_fix_packages),
            ask = r.getString(R.string.data_fix_ask),
            withheld = r.getString(R.string.data_fix_withheld),
        )
    }
}
