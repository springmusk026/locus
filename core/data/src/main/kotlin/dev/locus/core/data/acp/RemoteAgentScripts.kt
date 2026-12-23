package dev.locus.core.data.acp

import dev.locus.core.agent.tools.RemoteJobs

/**
 * The shell Locus runs around an agent on an SSH machine (docs/design/external-agents.md, "When the SSH connection
 * drops"): the line that says which process runs the agent, and the script that stops one left behind by a connection
 * that dropped.
 *
 * A process is known by its pid and its start: field 22 of /proc/PID/stat (clock ticks since boot; the fields are
 * counted after the last ") ", as the command's name may hold anything), else `LC_ALL=C ps -o lstart= -p PID` with its
 * blanks as `_` (macOS and the BSDs), else nothing.
 */
internal object RemoteAgentScripts {
    /**
     * POSIX sh that prints [RemoteProgram.MARK], the pid of the shell that runs it ($PPID: the login shell, the root of
     * the agent's process tree) and that shell's start. It runs as `sh -c '…'` in the user's login shell, which may be
     * fish: no single quote and no backslash in it, so every shell keeps it as it is. It reads nothing from stdin (the
     * agent's), and it always ends well, so the agent starts even when the machine can't say who it is.
     */
    const val ANNOUNCE = "p=\$PPID; s=\$(sed -n \"s/.*) //p\" /proc/\$p/stat 2>/dev/null | cut -d\" \" -f20); " +
        "[ -n \"\$s\" ] || s=\$(echo \$(LC_ALL=C ps -o lstart= -p \$p 2>/dev/null) | tr \" \" _); " +
        "echo \"${RemoteProgram.MARK}\$p \$s\"; exit 0"

    /** What [stop] prints when it stopped the program, and when the program was already gone (or is another process now). */
    const val STOPPED = "@@locus-left stopped"
    const val GONE = "@@locus-left gone"

    /** What [stop] prints when it couldn't see what the program started, or some of it still runs: no other copy may start then. */
    const val CANT = "@@locus-left still-there"

    /**
     * Stops [program] and everything it started, as [RemoteJobs.stop] stops a job: only while its pid still runs and
     * started when it said (a pid used again by another process is left alone). The tree is collected with
     * `pgrep -P`, frozen, sent TERM and thawed; whatever of it still runs after 3 s (each process checked by its own
     * start again, and the root's new children collected if the root is still the same) gets KILL. Without `pgrep` the
     * children are read from /proc. It says [STOPPED] only when none of them runs any more.
     */
    fun stop(program: RemoteProgram): String {
        require(program.valid) { "not a program to stop" }
        val check = $$"""command -v pgrep >/dev/null 2>&1 || [ -r /proc/self/stat ] || { echo "$$CANT"; exit 0; }"""
        val stop = $$"""
            same "$${program.pid}" "$${program.start}" || { echo "$$GONE"; exit 0; }
            if halt "$${program.pid}" "$${program.start}"; then echo "$$STOPPED"; else echo "$$CANT"; fi
        """.trimIndent()
        return RemoteJobs.portable(listOf(check, PROCESSES, stop).joinToString("\n"))
    }

    /**
     * Shell functions about processes, for [stop] and [KeptScripts]: `st PID` prints a process's start, `same PID START`
     * whether that very process still runs, and `halt PID START` stops it and everything it started, false when some of
     * it still runs.
     */
    val PROCESSES = $$"""
        st() { x=$(sed -n "s/.*) //p" /proc/$1/stat 2>/dev/null | cut -d" " -f20); [ -n "$x" ] || x=$(echo $(LC_ALL=C ps -o lstart= -p "$1" 2>/dev/null) | tr " " _); echo "$x"; }
        dead() { [ "$(sed -n "s/.*) //p" /proc/$1/stat 2>/dev/null | cut -d" " -f1)" = Z ]; }
        same() { [ -n "$2" ] && kill -0 "$1" 2>/dev/null && [ "$(st "$1")" = "$2" ] && ! dead "$1"; }
        if command -v pgrep >/dev/null 2>&1; then kids() { pgrep -P "$1" 2>/dev/null; }
        else kids() { for q in /proc/[0-9]*/stat; do [ "$(sed -n "s/.*) //p" "$q" 2>/dev/null | cut -d" " -f2)" = "$1" ] && { q=${q#/proc/}; echo "${q%/stat}"; }; done; }; fi
        tree() { echo "$1=$(st "$1")"; for y in $(kids "$1"); do tree "$y"; done; }
        pids() { for q in $1; do echo "${q%%=*}"; done; }
        alive() { for q in $1; do same "${q%%=*}" "${q#*=}" && echo "$q"; done; }
        halt() {
          same "$1" "$2" || return 0
          all=$(tree "$1"); k=$(pids "$all")
          kill -STOP $k 2>/dev/null; kill -TERM $k 2>/dev/null; kill -CONT $k 2>/dev/null
          i=0; while [ $i -lt 15 ] && [ -n "$(alive "$all")" ]; do sleep 0.2 2>/dev/null || sleep 1; i=$((i + 1)); done
          same "$1" "$2" && all="$all $(tree "$1")"
          k=$(pids "$(alive "$all")")
          [ -z "$k" ] || { kill -KILL $k 2>/dev/null; sleep 1; }
          [ -z "$(alive "$all")" ]
        }
    """.trimIndent()
}
