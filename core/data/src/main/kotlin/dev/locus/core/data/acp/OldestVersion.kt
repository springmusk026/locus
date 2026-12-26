package dev.locus.core.data.acp

import dev.locus.core.data.updates.Versions
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalDate

/**
 * The oldest [version] of an agent that keeps working [from] a day its vendor gave (docs/design/external-agents.md,
 * "Versions that stop working"). [version] is of what the agent reports about itself: for one behind an ACP adapter,
 * the adapter's own number.
 */
data class OldestVersion(val version: String, val from: LocalDate, val why: Why, /** Where the vendor says so. */ val source: String) {
    /** What stops, for the words the user reads. */
    enum class Why { AUTO_MODE }

    /** Whether the agent that says it's [reported] is older. False when it doesn't say, or in a way that can't be read: nothing is claimed then. */
    fun isAfter(reported: String?): Boolean = reported != null && (Versions.compare(reported, version) ?: 0) < 0

    /** Whether it has stopped by [today]. */
    fun begun(today: LocalDate): Boolean = !today.isBefore(from)
}

/** An agent's `--version`, asked of the program itself where no chat has heard it yet. */
internal object AgentVersion {
    /** Long enough for a Node program to start on a phone. */
    private const val TIMEOUT_MS = 15_000L
    private const val MAX_CHARS = 500
    private const val WATCHDOG_S = 10
    private val VERSION = Regex("v?\\d+\\.\\d+\\.\\d+(?:[-+][0-9A-Za-z.+-]+)?")

    /** The line to run. Nothing to read: a version that doesn't know the flag starts its server and ends at once. */
    fun command(spec: ExternalAgentSpec): String = "${spec.binary} --version </dev/null 2>/dev/null"

    /** [command] in POSIX sh, stopped after a while: a Mac has no `timeout`. */
    fun guarded(spec: ExternalAgentSpec): String =
        "{ ${command(spec)} & p=\$!; ( sleep $WATCHDOG_S; kill \$p ) >/dev/null 2>&1 & w=\$!; wait \$p; kill \$w; } 2>/dev/null | head -n 1"

    /** What [spec]'s program in Locus's Linux prints for it; null when it doesn't run or fails. */
    suspend fun ask(linux: LinuxEnvironment, spec: ExternalAgentSpec): String? =
        runCatchingCancellable { spec.inLinux { linux.run(spec.onPhone(command(spec)), timeoutMs = TIMEOUT_MS, maxChars = MAX_CHARS) } }
            .getOrNull()?.takeIf { it.exitCode == 0 && !it.timedOut }?.output

    /** The version in the program's [output]: a line that is nothing else; null when there's none. */
    fun of(output: String): String? = output.lineSequence().map { it.trim() }.firstOrNull(VERSION::matches)
}

/**
 * The version each agent in Locus's Linux says it is, by id: as a chat heard it, or from the program itself ([ask], its
 * `--version` output or null) for one with an [ExternalAgentSpec.oldest]. In memory.
 */
class PhoneAgentVersions(private val ask: suspend (ExternalAgentSpec) -> String?) {
    private val _states = MutableStateFlow<Map<String, String>>(emptyMap())
    val states: StateFlow<Map<String, String>> = _states.asStateFlow()

    /**
     * Asks those of [present], the agents that are there, whose version matters, until one says it's new enough: starting a
     * program only for that is slow on a phone, and a newer one doesn't get older.
     */
    suspend fun look(present: List<ExternalAgentSpec>) {
        _states.update { known -> known.filterKeys { id -> present.any { it.id == id } } }
        val open = present.filter { spec -> spec.oldest != null && _states.value[spec.id].let { it == null || spec.oldest.isAfter(it) } }
        for (spec in open) ask(spec)?.let(AgentVersion::of)?.let { heard(spec.id, it) }
    }

    fun heard(agentId: String, version: String) = _states.update { it + (agentId to version) }

    /** Another version was just installed. */
    fun forget(agentId: String) = _states.update { it - agentId }
}
