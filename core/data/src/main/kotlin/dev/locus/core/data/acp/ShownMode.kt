package dev.locus.core.data.acp

/**
 * A chat opened again never starts in a looser mode than it last showed ([ExternalTranscript.mode];
 * docs/design/external-agents.md, "The mode of a chat opened again"). An agent decides by itself which mode a saved session
 * comes back in, and may not know the user's last switch: claude-agent-acp 0.120.1 takes the mode of the last prompt, so one
 * sent in Auto brings that back though the user left it since, and for one sent in Bypass permissions it may start in Auto.
 */
internal object ShownMode {
    private const val LOOSEST = 4
    private const val ACP_MODES = "https://agentclientprotocol.com/protocol/session-modes#"

    /**
     * How much the modes Locus knows let an agent do without asking, 0 the least; ids as each agent's source has them:
     * claude-agent-acp src/session-mode.ts (0.120.1), codex-acp src/AgentMode.ts (2.18.0), Gemini CLI packages/core/src/policy/types.ts
     * (0.74.0), Copilot's and Kiro's from their `session/new` answers (src/test/resources/acp).
     */
    private val LOOSENESS: Map<String, Int> = mapOf(
        "plan" to 0, "read-only" to 0, "${ACP_MODES}plan" to 0, "kiro_planner" to 0,
        "default" to 1, "external-sandbox" to 1, "${ACP_MODES}agent" to 1, "build" to 1, "kiro_default" to 1, "kiro_guide" to 1,
        "acceptEdits" to 2, "autoEdit" to 2, "workspace-write" to 2,
        "auto" to 3, "agent" to 3,
        "bypassPermissions" to LOOSEST, "agent-full-access" to LOOSEST, "yolo" to LOOSEST, "${ACP_MODES}autopilot" to LOOSEST,
    )

    /**
     * The mode to set in a session that opened in [opened], for a chat that last showed [shown]; null: leave it. Never one
     * looser than either as far as Locus knows them: where it doesn't know one, the chat goes on in what the user last saw,
     * unless that asks nothing. Only when nothing that strict is offered is it the strictest there is.
     */
    fun after(shown: String?, opened: String?, offered: List<String>): String? {
        if (shown == null || opened == null || shown == opened) return null
        val limit = LOOSENESS[shown]
        val now = LOOSENESS[opened]
        return when {
            limit != null && now != null && now <= limit -> null
            limit == LOOSEST -> null
            shown in offered -> shown
            limit == null -> null
            else -> instead(limit, now, offered)
        }
    }

    /**
     * For a mode of looseness [limit] that is gone (another model, a rule on the account): the nearest one that asks at least
     * as much; without one, the strictest that is stricter than the one the session opened in ([now]; null: Locus doesn't know it).
     */
    private fun instead(limit: Int, now: Int?, offered: List<String>): String? {
        val known = offered.filter { it in LOOSENESS }
        return known.filter { LOOSENESS.getValue(it) <= limit }.maxByOrNull { LOOSENESS.getValue(it) }
            ?: known.minByOrNull { LOOSENESS.getValue(it) }?.takeIf { now != null && LOOSENESS.getValue(it) < now }
    }
}

/** The mode the chat is in, as its switcher shows it. */
internal val ExternalChatState.modeNow: String? get() = modeOption?.current ?: modes?.current

/** [mode] set in the session [this] opened, before anything of the user's is sent; throws when the agent refuses. */
internal suspend fun AcpSessionStart.inMode(c: AcpClient, mode: String): AcpSessionStart {
    val option = ExternalChatState(options = options).modeOption
    val after = if (option == null) {
        c.setMode(sessionId, mode)
        options
    } else {
        c.setConfigOption(sessionId, option, mode) ?: options.map { if (it === option) it.with(mode) else it }
    }
    return copy(options = after, modes = modes?.with(mode))
}
