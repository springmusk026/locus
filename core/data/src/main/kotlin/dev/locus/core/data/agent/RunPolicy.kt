package dev.locus.core.data.agent

import dev.locus.core.agent.Tool
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProjectPolicy
import dev.locus.core.model.ToolPolicy

/**
 * The user's tool permissions for one run of a chat in [projectId]: at each call, the stricter of what they were when
 * the run started ([start]) and what they are [now]. So Deny or Ask counts from the next call, and a run never gets
 * looser than it started: Allow, or a deleted project's permissions, count from the next one, as a wider choice of
 * backup models does ([TurnBackups]).
 */
internal class RunPolicy(
    private val tools: ToolCatalog,
    private val start: AppSettings,
    private val projectId: String?,
    private val now: suspend () -> AppSettings,
) {
    suspend fun policy(tool: Tool): ToolPolicy = ProjectPolicy.stricter(tools.policy(tool, start, projectId), tools.policy(tool, now(), projectId))

    /** In Auto: whether the tool's Ask is the user's own choice, as set now ([ToolCatalog.askedByChoice]). */
    suspend fun askedByChoice(tool: Tool): Boolean = tools.askedByChoice(tool, now(), projectId)

    /** Why [tool] is refused when another tool's setting does it ([ToolCatalog.routedDenial]), from the settings that refuse it. */
    suspend fun denial(tool: Tool): String? {
        val current = now()
        return tools.routedDenial(tool, if (tools.policy(tool, current, projectId) == ToolPolicy.DENY) current else start, projectId)
    }
}
