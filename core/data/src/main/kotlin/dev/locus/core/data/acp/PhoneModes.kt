package dev.locus.core.data.acp

/**
 * Which of an agent's modes work in Locus's Linux, for an agent whose own sandbox can't start there (Codex, #880;
 * docs/design/external-agents.md, "Codex on the phone"). [start]: the mode it starts in, which asks the user instead;
 * [env], the agent's own launch variables, picks it. [others]: more that work, only ever the
 * user's own choice. Any other mode isn't offered: one Locus doesn't know may need the sandbox too. [since]: the first
 * version of the agent's program that has [start]. [withheld]: the agent's `/` commands that don't keep to the mode
 * (they run commands without asking); they're neither offered nor sent.
 */
data class PhoneModes(val start: String, val others: Set<String>, val since: String, val env: Map<String, String>, val withheld: Set<String> = emptySet()) {
    private fun works(mode: String) = mode == start || mode in others

    /**
     * The [withheld] command [text] is, as the agent would read it, or null. codex-acp reads one with spaces or line
     * breaks around the slash and in any case too (src/CodexCommands.ts, `parseCommand`).
     */
    internal fun withheldIn(text: String): String? {
        val typed = text.trim(::blank)
        if (!typed.startsWith('/')) return null
        return typed.drop(1).trimStart(::blank).takeWhile { !blank(it) }.lowercase().takeIf { it in withheld }
    }

    /** What JavaScript's `trim` takes off: Kotlin's blanks and the byte order mark. */
    private fun blank(c: Char) = c.isWhitespace() || c == '\uFEFF'

    /** [all] with only the commands that are sent and the modes that work, the current one kept whatever it is, and [ExternalChatState.modeTrouble]. */
    internal fun fit(all: ExternalChatState): ExternalChatState {
        val state = all.copy(commands = all.commands.filterNot { withheldIn("/" + it.word) != null })
        val option = state.modeOption
        val offered = option?.choices?.map { it.value } ?: state.modes?.available?.map { it.id } ?: return state.copy(modeTrouble = null)
        return state.copy(
            options = state.options.map { o -> if (o === option) o.copy(choices = o.choices.filter { works(it.value) || it.value == o.current }) else o },
            modes = state.modes?.let { m -> m.copy(available = m.available.filter { works(it.id) || it.id == m.current }) },
            modeTrouble = when {
                start in offered -> null
                older(state.agent?.version) -> ModeTrouble.OUTDATED
                works(option?.current ?: state.modes?.current.orEmpty()) -> null
                else -> ModeTrouble.NOT_ALLOWED
            },
        )
    }

    /** [state] is in a mode that doesn't work here, and [start] is there to go to. */
    internal fun strayed(state: ExternalChatState): Boolean {
        val option = state.modeOption
        val modes = state.modes
        return when {
            option != null -> !works(option.current) && option.choices.any { it.value == start }
            modes != null -> !works(modes.current) && modes.available.any { it.id == start }
            else -> false
        }
    }

    /**
     * [opened] in [start], set before anything of the user's is sent, whatever mode the agent says it's in: Codex's adapter
     * can report [start] while Codex itself still has the permissions it was opened with. An agent without [start] stays as
     * it is. Throws when the agent refuses, so the chat never goes on with other permissions than it shows.
     */
    internal suspend fun settle(c: AcpClient, opened: AcpSessionStart): AcpSessionStart {
        val state = ExternalChatState(modes = opened.modes, options = opened.options)
        val offered = state.modeOption?.choices?.map { it.value } ?: state.modes?.available?.map { it.id }.orEmpty()
        if (start !in offered) return opened
        val option = state.modeOption
        val after = if (option == null) {
            c.setMode(opened.sessionId, start)
            opened.options
        } else {
            c.setConfigOption(opened.sessionId, option, start) ?: opened.options.map { if (it === option) it.with(start) else it }
        }
        return opened.copy(options = after, modes = opened.modes?.with(start))
    }

    /** [version] ("2.16.1") is before [since]; one that can't be read counts as before: installing again does no harm. */
    private fun older(version: String?): Boolean {
        val (has, needs) = numbers(version.orEmpty()) to numbers(since)
        return needs.indices.firstNotNullOfOrNull { i -> (has.getOrElse(i) { 0 } - needs[i]).takeIf { it != 0 } }?.let { it < 0 } ?: false
    }

    private fun numbers(version: String) = version.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }

    companion object {
        /**
         * What Codex's sandbox prints when it can't start (openai/codex codex-rs/linux-sandbox/src/linux_run_main.rs,
         * `exit_with_bwrap_build_error`, at rust-v0.179.0): the command didn't run.
         */
        private const val SANDBOX_ERROR = "error building bubblewrap command:"

        /** [call] failed because the agent's own sandbox couldn't start. */
        fun sandboxFailed(call: AcpToolCall): Boolean = call.status == AcpToolStatus.FAILED && call.content.any { c ->
            when (c) {
                is AcpToolContent.Text -> SANDBOX_ERROR in c.text
                is AcpToolContent.Terminal -> SANDBOX_ERROR in c.output.orEmpty()
                else -> false
            }
        }
    }
}

/** Why the mode that works on the phone ([PhoneModes.start]) isn't there. */
enum class ModeTrouble {
    /** The installed program is from before that mode: installing Locus's version brings it. */
    OUTDATED,

    /** The program is new enough but doesn't offer it (rules on the user's account or in the agent's settings forbid it), and the chat is in one that fails. */
    NOT_ALLOWED,
}

/** The session's mode as an option; it supersedes [ExternalChatState.modes]. */
internal val ExternalChatState.modeOption: AcpConfigOption? get() = options.firstOrNull { it.category == AcpConfigOption.MODE && !it.boolean }
