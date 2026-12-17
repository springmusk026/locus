package dev.locus.core.data.fix

import android.content.res.Resources
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.data.R
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentPhoneStatus
import dev.locus.core.data.acp.ExternalAgentSpec
import dev.locus.core.data.acp.ExternalAgents
import dev.locus.core.data.acp.ExternalChatInfo
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.updates.UpdateBuild
import dev.locus.core.datastore.SecretStore
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.model.FixRequest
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

/** A chat "Fix with …" made: open [chatId] with [draft] in its box. [agent] null: Locus's own chat. */
data class FixOpened(val chatId: String, val draft: String, val agent: FixTarget?)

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
    private val secrets: SecretStore,
    private val linux: LinuxEnvironment,
    private val build: UpdateBuild,
    private val platform: () -> Platform,
) {
    @Inject constructor(
        agents: ExternalAgents,
        conversations: ConversationRepository,
        settings: SettingsRepository,
        secrets: SecretStore,
        linux: LinuxEnvironment,
        build: UpdateBuild,
    ) : this(agents, conversations, settings, secrets, linux, build, Platform::current)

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
     * A new chat for [request] with its draft, in the agent [target] picks when that agent takes the chat, else in
     * Locus's chat. Nothing is sent and nothing runs: the caller opens the chat with the draft in its box.
     */
    suspend fun open(request: FixRequest, words: FixDraft.Words = FixDraft.Words()): FixOpened = open(request, words, target.first())

    internal suspend fun open(request: FixRequest, words: FixDraft.Words, agent: FixTarget?): FixOpened {
        val draft = draft(request, words)
        val chat = conversations.create(settings.current().defaultProviderId)
        val adopted = agent != null && runCatching { agents.adopt(chat.id, agent.agentId, hostId = null) }.getOrNull() == ConversationRepository.Adoption.ADOPTED
        return FixOpened(chat.id, draft, agent.takeIf { adopted })
    }

    /** [request]'s draft: its log (or the service's), the environment, all scrubbed of the vault's values and credential shapes. */
    internal suspend fun draft(request: FixRequest, words: FixDraft.Words): String {
        val log = request.log.ifBlank { request.serviceId?.let { id -> withContext(Dispatchers.IO) { runCatching { linux.serviceLog(id) }.getOrNull() } }.orEmpty() }
        val scrubber = SecretScrubber(runCatching { secrets.valuesForScrubbing() }.getOrDefault(emptyList()))
        // Values handed to Linux programs (a local MCP server's keys) first, then the vault's and every known credential shape.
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
        return FixDraft.build(request.copy(log = log), env, scrub, words)
    }

    companion object {
        /** Agents that can take a chat on the phone now. */
        private val READY = setOf(AgentPhoneStatus.READY, AgentPhoneStatus.RUNNING)

        /**
         * The agent of the newest chat on the phone whose agent is ready; else the first ready agent in [specs]' order;
         * else null (Locus). An agent only on a computer over SSH isn't picked: the failure is in the phone's Linux.
         */
        fun choose(specs: List<ExternalAgentSpec>, statuses: Map<String, AgentPhoneStatus>, chats: List<ExternalChatInfo>): FixTarget? {
            val ready = specs.filter { it.runsOnPhone && statuses[it.id] in READY }
            if (ready.isEmpty()) return null
            val last = chats.filter { it.hostId == null }.sortedByDescending { it.updatedAt }
                .firstNotNullOfOrNull { chat -> ready.firstOrNull { it.id == chat.agentId } }
            val spec = last ?: ready.first()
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
        )
    }
}
