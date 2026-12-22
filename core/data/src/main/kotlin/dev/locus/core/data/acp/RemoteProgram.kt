package dev.locus.core.data.acp

/**
 * An agent's program on an SSH machine, as it announced itself before it started ([RemoteAgentScripts.ANNOUNCE]): the
 * login shell that runs it, the root of its process tree, by [pid], and when that process started ([start]), so a later
 * stop can tell it from another process that got the same pid. [start] is empty when the machine couldn't say; such a
 * program is never stopped (docs/design/external-agents.md, "When the SSH connection drops").
 */
data class RemoteProgram(val pid: Long, val start: String) {
    /** Whether it can be put in a script as it is: a pid, and a start of the characters [START] allows. */
    val valid: Boolean get() = pid > 0 && START.matches(start)

    companion object {
        /** How the announcement's line starts on the agent's stdout: not ACP, so the transport takes it out. */
        const val MARK = "@@locus-agent "

        /** A start time as /proc (clock ticks) or `ps -o lstart` (blanks as `_`) gives it. */
        private val START = Regex("[A-Za-z0-9:_.-]+")
        private val PID = Regex("[0-9]{1,10}")

        /** The program [line] announces; null when it isn't the announcement or its pid isn't one. */
        fun parse(line: String): RemoteProgram? {
            val parts = line.takeIf { it.startsWith(MARK) }?.removePrefix(MARK)?.trim()?.split(' ', limit = 2).orEmpty()
            val pid = parts.firstOrNull()?.takeIf { PID.matches(it) }?.toLongOrNull()?.takeIf { it > 0 } ?: return null
            val start = parts.getOrNull(1)?.trim().orEmpty()
            return RemoteProgram(pid, if (START.matches(start)) start else "")
        }
    }
}
