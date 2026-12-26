package dev.locus.core.data.acp

import dev.locus.core.agent.SecretScrubber
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.data.repository.ProjectRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/** What a chat's agent is told about where it runs (docs/design/external-agents.md, "What an agent is told"). */
data class AgentBrief(
    /** The exact text, as it's sent. */
    val text: String,
    /** The project whose instructions these are; null outside projects. */
    val projectName: String? = null,
    val instructions: Instructions = Instructions.NONE,
) {
    /** The project's own instructions, written in Locus. */
    enum class Instructions {
        /** No project, or it has none. */
        NONE,

        /** The user hasn't let this agent have them. */
        OFF,
        SENT,

        /** Left out: Locus's keys can't be read now, so they couldn't be checked for one. */
        UNCHECKED,
    }
}

/**
 * Makes the text an agent gets on top of its own system prompt, when it takes one ([AcpAgentInfo.systemPrompt]): fixed facts
 * about where it runs and, only where the user switched that on, the instructions they wrote for the project in Locus,
 * with every saved key taken out. Never memory, and never a file of the project's: those the agent reads itself.
 */
@Singleton
class AgentBriefs @Inject constructor(
    private val settings: SettingsRepository,
    private val projects: ProjectRepository,
    private val vault: SecretStore,
) {
    suspend fun of(agentId: String, onPhone: Boolean, projectId: String?): AgentBrief {
        val facts = if (onPhone) ON_PHONE else ON_MACHINE
        val project = projects.get(projectId) ?: return AgentBrief(facts)
        // A file that can't be read is as if there were none: the chat still opens.
        val written = try {
            projects.instructions(project.id).trim()
        } catch (_: java.io.IOException) {
            ""
        }
        val sends = agentId in settings.current().agentInstructions[project.id].orEmpty()
        val clean = if (sends && written.isNotEmpty()) scrubbed(written) else null
        return when {
            written.isEmpty() -> AgentBrief(facts, project.name)
            !sends -> AgentBrief(facts, project.name, AgentBrief.Instructions.OFF)
            clean == null -> AgentBrief(facts, project.name, AgentBrief.Instructions.UNCHECKED)
            else -> AgentBrief("$facts\n\n$HEADING\n\n$clean", project.name, AgentBrief.Instructions.SENT)
        }
    }

    /** Lets [agentId] have [projectId]'s instructions, or no longer: from its next start. */
    suspend fun setInstructions(projectId: String, agentId: String, on: Boolean) = settings.setAgentInstructions(projectId, agentId, on)

    /** [text] without any saved key; null when they can't be read, so nothing goes out unchecked. */
    private suspend fun scrubbed(text: String): String? = runCatchingCancellable {
        // While the vault is closed [SecretStore.valuesForScrubbing] is empty rather than failing.
        vault.requireOpen()
        SecretScrubber(vault.valuesForScrubbing()).scrub(text).take(AgentHome.PROJECT_INSTRUCTIONS_MAX)
    }.getOrNull()

    companion object {
        const val ON_PHONE = "You're running inside Locus, an Android app, on the user's phone. The system is Alpine Linux with musl libc " +
            "and busybox, under proot; install packages with apk. You look like root, but only inside proot. A sandbox can't be started in it: " +
            "Docker, bubblewrap and user namespaces don't work. The user reads your replies on the phone's screen. A page you serve on " +
            "localhost is on the phone too: the user can open it in Locus's browser at http://localhost:PORT."

        const val ON_MACHINE = "You were started over SSH by Locus, an Android app. The user reads your replies on a phone. localhost here is " +
            "this machine, not the phone, so the user can't open a page you serve on localhost there."

        const val HEADING = "The user's own instructions for this project, written in Locus:"
    }
}

/**
 * Opens a session with [brief]'s text in it when the agent takes one ([info]). An agent that refuses the text (-32602: Codex
 * does for a changed one while it works) opens it without: the chat matters more, and [ExternalChatState.briefRefused] says so.
 */
internal suspend fun MutableStateFlow<ExternalChatState>.openTold(
    info: AcpAgentInfo?,
    brief: suspend () -> String?,
    open: suspend (told: String?) -> AcpSessionStart,
): AcpSessionStart {
    val told = if (info?.systemPrompt == true) brief() else null
    return try {
        open(told).also { update { it.copy(briefRefused = false) } }
    } catch (e: AcpException) {
        if (told == null || e.code != AcpException.INVALID_PARAMS) throw e
        open(null).also { update { it.copy(briefRefused = true) } }
    }
}
