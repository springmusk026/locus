package dev.locus.core.data.acp

import dev.locus.core.agent.tools.RemoteJobs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** How long a kept agent's keeper waits for what (docs/design/external-agents.md, "Keeping the turn alive"); tests shorten it. */
data class KeptLimits(
    /** A turn runs and no phone was heard: the agent is stopped after this. The user's setting. */
    val away: Duration,
    /** No turn runs and no phone is there: stopped after this. */
    val idle: Duration = 3.minutes,
    /** How long the output of an agent that ended waits to be fetched. */
    val output: Duration = 24.hours,
    /** How often the keeper looks. */
    val tick: Duration = 10.seconds,
    /** The most the agent's output may take on the machine's disk. */
    val bytes: Long = MAX_BYTES,
) {
    private companion object {
        const val MAX_BYTES = 256L * 1024 * 1024
    }
}

/**
 * The shell that keeps an agent on an SSH machine working when its connection drops (docs/design/external-agents.md,
 * "Keeping the turn alive", which says what each file is). [start] writes three scripts into the run's own folder and
 * starts [KEEP] detached; [attach] and [stop] run the other two. POSIX sh and ordinary tools. The scripts are fixed text:
 * the chat's and the run's ids are checked, and the agent's command line is quoted and is only ever an argument. A folder
 * is emptied by the names of its own files, never recursively.
 */
internal object KeptScripts {
    private val ID = Regex("[A-Za-z0-9-]{1,64}")

    /** How [ATTACH]'s first own line starts on stdout, before the agent's output byte for byte; and its lines on stderr. */
    const val ATTACHED = "@@locus-attach "
    const val SAYS = "@@locus-keep "

    /** What [start] and [stop] print. */
    const val STARTED = "@@locus-keep ok"
    const val STOPPED = "@@locus-keep stopped"

    /** An earlier run of the chat couldn't be stopped: no other copy may start. */
    const val STILL_THERE = "@@locus-keep still-there"

    fun valid(id: String): Boolean = ID.matches(id)

    private fun script(chatId: String, run: String, name: String): String {
        require(valid(chatId) && valid(run)) { "bad run" }
        return "sh \"\$HOME/.locus-jobs/agents/$chatId/$run/$name\""
    }

    /** Attaches the channel that runs it to [run], its output from byte [from] on. */
    fun attach(chatId: String, run: String, from: Long): String = script(chatId, run, "attach") + " $from"

    /** Stops [run]: the agent, everything it started and its keeper; then its folder goes. */
    fun stop(chatId: String, run: String): String = script(chatId, run, "stop")

    /** Stops every run of [chatId], as [start] does first: prints [STOPPED] when none is left, else [STILL_THERE]. */
    fun stopAll(chatId: String): String {
        require(valid(chatId)) { "bad chat" }
        val stop = $$"""
            for r in "$HOME/.locus-jobs/agents/$$chatId"/*/; do
              r=${r%/}
              [ ! -f "$r/stop" ] || [ "$(sh "$r/stop" 2>/dev/null)" = "$$STOPPED" ] || { echo "$$STILL_THERE"; exit 0; }
            done
            echo "$$STOPPED"
        """.trimIndent()
        return RemoteJobs.portable(stop)
    }

    /**
     * Starts [command] (as [AgentLauncher.agentCommand] gives it) as [run] of chat [chatId]: every earlier run of the chat
     * is stopped first. Prints [STARTED], [STILL_THERE], or why the machine can't; anything else is a shell that can't.
     */
    fun start(chatId: String, run: String, command: String, limits: KeptLimits): String {
        require(valid(chatId) && valid(run)) { "bad run" }
        val times = listOf(limits.away, limits.idle, limits.output, limits.tick).joinToString(" ") { it.inWholeSeconds.coerceAtLeast(1).toString() }
        val begin = $$"""
            no() { echo "$${SAYS}no $1"; exit 0; }
            [ "$(command -v printf)" = printf ] || no printf
            for x in mkfifo nohup tail grep sed cut tr wc find mv ps; do command -v $x >/dev/null 2>&1 || no $x; done
            command -v pgrep >/dev/null 2>&1 || [ -r /proc/self/stat ] || no pgrep
        """.trimIndent()
        val folder = $$"""
            umask 077
            a="$HOME/.locus-jobs/agents"; c="$a/$$chatId"; d="$c/$$run"
            mkdir -p "$a" 2>/dev/null && chmod 700 "$a" 2>/dev/null || no home
            for r in "$c"/*/; do
              r=${r%/}
              [ -d "$r" ] || continue
              [ ! -f "$r/stop" ] || [ "$(sh "$r/stop" 2>/dev/null)" = "$$STOPPED" ] || { echo "$$STILL_THERE"; exit 0; }
              wipe "$r"
            done
            for r in "$a"/*/*/; do
              r=${r%/}
              [ -d "$r" ] && [ -n "$(find "$r" -prune -mtime +1 2>/dev/null)" ] || continue
              rd "$r/pid" && same "$v1" "$v2" || wipe "$r"
            done
            { mkdir -p "$d" && cd "$d"; } 2>/dev/null || no home
            { mkfifo in to && ( exec 3<>in ); } 2>/dev/null || { wipe "$d"; no mkfifo; }
            { : >out && : >err && echo 0 >got && echo 0 >turn && echo 0 >beat; } 2>/dev/null || { wipe "$d"; no home; }
        """.trimIndent()
        val go = $$"""
            [ "$(tail -n 1 stop 2>/dev/null)" = "exit 0" ] || { wipe "$d"; no space; }
            nohup sh "$d/keep" "$d" $$times $${limits.bytes} $${RemoteJobs.quote(command)} </dev/null >/dev/null 2>&1 &
            k=$!
            put pid "$k $(st $k)"
            echo "$$STARTED"
            exit 0
        """.trimIndent()
        val files = listOf("keep" to KEEP, "attach" to ATTACH, "stop" to STOP).map { (name, text) -> "cat >$name <<'$EOF'\n$FUNCTIONS\n$text\n$EOF" }
        return RemoteJobs.portable((listOf(begin, FUNCTIONS, folder) + files + go).joinToString("\n"))
    }

    private const val EOF = "LOCUS_KEPT"

    /**
     * [RemoteAgentScripts.PROCESSES]; `rd FILE` reads its first line's words into v1, v2 and v3; `put FILE WORDS` writes one
     * so that nobody sees it half written; `wipe DIR` deletes a run's folder.
     */
    private val FUNCTIONS = RemoteAgentScripts.PROCESSES + "\n" + $$"""
        rd() { v1= v2= v3=; { read -r v1 v2 v3 <"$1"; } 2>/dev/null; [ -n "$v1" ]; }
        put() { echo "$2" >"$1.tmp" && mv -f "$1.tmp" "$1"; }
        wipe() {
          [ -n "$1" ] && [ -d "$1" ] || return 0
          for x in keep attach stop in to out err got beat turn pid prog feeder att why end; do rm -f "$1/$x" "$1/$x.tmp"; done
          rmdir "$1/lock" "$1" "${1%/*}" 2>/dev/null
        }
    """.trimIndent()

    /**
     * `keep DIR AWAY IDLE OUTPUT TICK BYTES COMMAND`: the feeder (`in` to the agent, each line once and only whole), the
     * agent, and the watch that stops it; then waits for its output to be fetched.
     */
    private val KEEP = $$"""
        d=$1 limit=$2 grace=$3 hold=$4 tick=$5 max=$6
        cd "$d" || exit 1
        umask 077
        exec 3<>in || exit 1
        feed() {
          n=0 b=0
          while IFS=' ' read -r s k j; do
            case $s in
              h) ;;
              t) case $k$j in ''|*[!0-9]*) ;; *) put turn "$k ${j:-0}" ;; esac ;;
              ''|*[!0-9]*) continue ;;
              *) [ "$s" = $((n + 1)) ] && [ "${#j}" = "$k" ] || continue
                 printf '%s\n' "$j" || return
                 n=$s; put got "$n" ;;
            esac
            b=$((b + 1)); put beat $b
          done
        }
        answered() {
          z=$(wc -c <out); [ $z -gt $seen ] || return 1
          if tail -c +$((seen + 1)) out | LC_ALL=C grep '"id" *: *'"$1"' *[,}]' | LC_ALL=C grep -v '"method" *:' | grep . >/dev/null; then return 0; fi
          seen=$((z - 65536)); [ $seen -gt $2 ] || seen=$2
          return 1
        }
        watch() {
          away=0 last= over= turn=0 seen=0
          while sleep "$tick"; do
            [ -f "$d/keep" ] || { halt $a "$as"; return; }
            [ $(($(wc -c <out) + $(wc -c <err))) -le "$max" ] || { echo disk >why; halt $a "$as"; return; }
            rd turn; id=${v1:-0} from=${v2:-0}
            [ "$id" = "$turn" ] || { turn=$id seen=$from over=; }
            rd beat; b=$v1
            here=; rd att && same "$v1" "$v2" && here=1
            if [ -n "$here" ] && { [ "$id" = 0 ] || [ "$b" != "$last" ]; }; then away=0; else away=$((away + tick)); fi
            last=$b
            [ $((away * 2)) -ge "$grace" ] || continue
            [ "$id" = 0 ] || [ -n "$over" ] || { answered "$id" "$from" && over=1; }
            if [ "$id" = 0 ] || [ -n "$over" ]; then
              [ $away -lt "$grace" ] || { echo idle >why; halt $a "$as"; return; }
            elif [ $away -ge "$limit" ]; then echo limit >why; halt $a "$as"; return; fi
          done
        }
        feed <&3 >to 2>/dev/null &
        f=$!
        sh -c "$7" <to >>out 2>>err 3>&- &
        a=$!; as=$(st $a)
        put prog "$a $as"; put feeder $f
        watch 3>&- </dev/null >/dev/null 2>&1 &
        w=$!
        wait $a; c=$?
        kill $f 2>/dev/null
        y=exit; rd why && y=$v1
        put end "$c $y $(wc -c <out | tr -d ' ')"
        [ "$y" != exit ] || kill $w 2>/dev/null
        n=0; while [ -f "$d/keep" ] && [ $n -lt "$hold" ]; do sleep "$tick"; n=$((n + tick)); done
        cd / && wipe "$d"
        exit 0
    """.trimIndent()

    /**
     * `attach FROM` on an SSH channel: one at a time; ends with the channel's input. It copies `err` itself, through one
     * open file that remembers how far it got, so all the agent wrote there comes before the line that says it ended.
     */
    private val ATTACH = $$"""
        cd "${0%/*}" || exit 1
        d=$(pwd); run=${d##*/}; from=$1; me=$$
        umask 077
        i=0; until mkdir lock 2>/dev/null; do [ -f keep ] || exit 1; i=$((i + 1)); [ $i -lt 20 ] || { rmdir lock 2>/dev/null; i=0; }; sleep 0.5 2>/dev/null || sleep 1; done
        rd att && halt "$v1" "$v2"
        put att "$me $(st $me)"
        rmdir lock
        rd pid; kp=$v1 ks=$v2
        up=; [ -f end ] || { same "$kp" "$ks" && up=1; }
        rd got
        printf '\n%s\n' "@@locus-attach $run ${v1:-0}"
        exec 4<&0
        tail -c "+$((from + 1))" -f out 4<&- </dev/null & t=$!
        exec 5<err
        cat <&5 | tail -c 4000 >&2
        if [ -n "$up" ]; then { echo; exec cat <&4; } >in & c=$!; else cat <&4 >/dev/null & c=$!; fi
        g= told= n=0
        while kill -0 $c 2>/dev/null && kill -0 $t 2>/dev/null; do
          rd got && [ "$v1" != "$g" ] && { g=$v1; echo "@@locus-keep $run got $g" >&2; }
          rd att && [ "$v1" = "$me" ] || break
          over=; [ -z "$told" ] && rd end && over=1
          cat <&5 >&2
          if [ -z "$told" ]; then
            if [ -n "$over" ]; then echo "@@locus-keep $run end $v1 $v2 $v3" >&2; told=1
            elif [ $((n % 15)) = 0 ] && ! same "$kp" "$ks"; then [ -f end ] || { echo "@@locus-keep $run end 0 lost $(wc -c <out | tr -d ' ')" >&2; told=1; }; fi
          fi
          n=$((n + 1)); sleep 1
        done
        kill $c $t 2>/dev/null
        exit 0
    """.trimIndent()

    /** The agent gets its end of input first, as a closed connection gives it; then whatever still runs of it, or of what it had started by then, is stopped. */
    private val STOP = $$"""
        cd "${0%/*}" || exit 1
        d=$(pwd)
        rd att && halt "$v1" "$v2"
        rd pid; kp=$v1 ks=$v2
        pre=; rd prog && same "$v1" "$v2" && pre=$(tree "$v1")
        if same "$kp" "$ks"; then
          rd feeder && kill "$v1" 2>/dev/null
          if rd prog; then n=0; while [ $n -lt 10 ] && same "$v1" "$v2"; do sleep 0.2 2>/dev/null || sleep 1; n=$((n + 1)); done; fi
        fi
        ok=1; halt "$kp" "$ks" || ok=
        rd prog && { halt "$v1" "$v2" || ok=; }
        k=$(pids "$(alive "$pre")")
        [ -z "$k" ] || { kill -TERM $k 2>/dev/null; sleep 1; k=$(pids "$(alive "$pre")"); [ -z "$k" ] || { kill -KILL $k 2>/dev/null; sleep 1; }; }
        [ -z "$(alive "$pre")" ] || ok=
        [ -n "$ok" ] || { echo "@@locus-keep still-there"; exit 0; }
        cd / && wipe "$d"; echo "@@locus-keep stopped"
        exit 0
    """.trimIndent()
}
