package dev.locus.core.data.acp

import dev.locus.core.agent.ReviewerFix

/** Where an external agent runs. */
sealed interface ExternalWhere {
    /** The session's folder as the agent sees it (absolute). */
    val cwd: String

    /** In Locus's Linux on the phone; [folder] is the session's folder relative to the workspace ("" for all of it). */
    data class Phone(val folder: String) : ExternalWhere {
        override val cwd: String get() = if (folder.isEmpty()) "/workspace" else "/workspace/$folder"
    }

    /** On the user's machine [hostId] ([hostLabel] for the header; empty when it was removed from Settings), in folder [cwd]. */
    data class Ssh(val hostId: String, val hostLabel: String, override val cwd: String) : ExternalWhere
}

/** Why an external agent isn't running, in terms the chat can explain (docs/design/external-agents.md, "States"). */
sealed interface ExternalProblem {
    /** Locus's Linux isn't set up (or can't run: [reason]). */
    data class LinuxMissing(val reason: String?) : ExternalProblem

    /** The agent's program isn't there: [install] is what to run (on the phone, Install does it). */
    data class NotInstalled(val install: String?) : ExternalProblem

    /** proot stopped it: a system call Android's filter refuses (Bun's "Bad system call"). Run it over SSH instead. */
    data class BadSystemCall(val stderr: String) : ExternalProblem

    /** It exited by itself with [code]. */
    data class Exited(val code: Int, val stderr: String) : ExternalProblem

    /** It didn't answer [method] (initialize, session/new, …) in time; [stderr] is the end of its output. */
    data class Timeout(val stderr: String, val method: String? = null) : ExternalProblem

    /**
     * The SSH machine couldn't be reached or refused ([message], SshService's words). [refused]: trying again can't help
     * ([dev.locus.core.remote.SshRefusedException]: an unknown machine, a host key not confirmed or not the one
     * confirmed, no credentials, the login rejected), so Locus doesn't by itself.
     */
    data class SshFailed(val message: String, val refused: Boolean = false) : ExternalProblem

    /** The SSH connection dropped while the agent ran, and reconnecting didn't work for a few minutes ([ExternalReconnect]). */
    data object SshDropped : ExternalProblem

    /**
     * The agent may still work on the machine ([KeptTransport]), and Locus stopped trying to reach it: after the time it
     * may work without the phone, or because the machine refused ([refused], SshService's words). Reconnect attaches again.
     */
    data class SshAway(val refused: String?) : ExternalProblem

    /** It speaks another ACP version. */
    data class Version(val version: Int) : ExternalProblem

    /** Anything else: [message] from the agent or the transport. */
    data class Failed(val message: String, val stderr: String = "") : ExternalProblem
}

/** What the chat is doing. */
sealed interface ExternalPhase {
    /** Not connected: never started, stopped, or ended with [problem]. */
    data class Offline(val problem: ExternalProblem? = null) : ExternalPhase

    data class Connecting(val step: Step) : ExternalPhase {
        enum class Step {
            STARTING,
            HANDSHAKE,
            SESSION,

            /** session/load is replaying a session Locus has no transcript of (one picked from the agent's list). */
            HISTORY,

            /** An agent-handled `authenticate` is running. */
            SIGN_IN,

            /**
             * The SSH connection dropped and Locus tries again by itself ([ExternalReconnect]): this step stays through
             * every attempt, whatever it is doing, until the session is open again or Locus gives up.
             */
            RECONNECTING,
        }
    }

    data object Ready : ExternalPhase

    /** A prompt turn is running since [since]. */
    data class Working(val since: Long, val stopping: Boolean = false) : ExternalPhase

    /**
     * The agent wants the user signed in first. [methods] are the agent's own; [terminal] is the command
     * to run in Locus's terminal when it can be run there (an agent on the phone). [why] says how Locus
     * knows; [stderr] is the end of the agent's output when it stopped answering.
     */
    data class SignIn(
        val methods: List<AcpAuthMethod>,
        val terminal: String?,
        val why: Why = Why.AUTH_REQUIRED,
        val stderr: String = "",
    ) : ExternalPhase {
        enum class Why {
            /** The agent answered "auth required" (-32000). */
            AUTH_REQUIRED,

            /** Before asking the agent: its sign-in file isn't there ([ExternalAgentSpec.credentialCheck]). */
            NO_CREDENTIAL,

            /** It didn't open a session in time and isn't signed in (Codex waits for a sign-in instead of answering). */
            TIMED_OUT,

            /** The agent itself says it isn't signed in (`auth/status`, or `auth/status_update` while the chat is open). */
            AGENT_SAID,

            /**
             * An agent that needs no sign-in ([ExternalAgentSpec.signInOptional]) has no free model it can use now, and
             * isn't signed in: signing in to a provider lets it use the user's own.
             */
            NO_FREE_MODELS,
        }
    }
}

/** A permission request waiting for the user: the tool call as it stands, and the agent's options. */
data class ExternalPermission(
    val id: Long,
    val call: AcpToolCall,
    val options: List<AcpPermissionOption>,
    /** Locus's own question (a write to the agent's settings), not the agent's. */
    val fromLocus: Boolean = false,
    /** In Auto, why it comes to the user all the same, for the card ([ExternalAuto]), and the Settings page that would change that. */
    val note: String? = null,
    val fix: ReviewerFix? = null,
    /** The reviewer looked at it and didn't let it run (a payment, say): it's allowed on its card in Locus only, as Locus's own are. */
    val flagged: Boolean = false,
)

data class ExternalChatState(
    val phase: ExternalPhase = ExternalPhase.Offline(),
    val transcript: ExternalTranscript = ExternalTranscript(),
    val modes: AcpModes? = null,
    val permissions: List<ExternalPermission> = emptyList(),
    /** How many of the agent's permission requests Auto is checking now ([ExternalAuto]): the agent waits for each. */
    val checking: Int = 0,
    val agent: AcpAgentInfo? = null,
    val commands: List<AcpCommand> = emptyList(),
    /** A message typed before the agent was ready, sent once it is. */
    val queued: String? = null,
    /** The files and pictures that go with [queued]. */
    val queuedBlocks: List<AcpPromptBlock> = emptyList(),
    /**
     * A message that never reached the agent: it was waiting for the agent to start, and the start failed or the
     * user pressed Stop. Its bubble stays, marked not sent, with Send again and Discard.
     */
    val unsent: ExternalUnsent? = null,
    /** The last message the agent answered with an error (not a sign-in): its words, for a banner with Retry. */
    val failed: ExternalFailure? = null,
    /** The session's options (model, effort, mode, fast mode…), as the agent last listed them; empty when it offers none. */
    val options: List<AcpConfigOption> = emptyList(),
    /** The agent's terminals (terminal/create) by id, live; a released one is kept in its tool call instead. */
    val terminals: Map<String, ExternalTerminalView> = emptyMap(),
    /** The agent's questions (elicitation/create) waiting for the user, oldest first, and links opened from them. */
    val questions: List<ExternalQuestion> = emptyList(),
    /**
     * A session picked from the agent's list whose earlier messages haven't come yet: the chat says they're loading
     * rather than showing an empty chat. False once session/load (or resume, or a new session) has answered.
     */
    val earlier: Boolean = false,
    /**
     * Messages sent while the agent worked, in order ([ExternalQueued]): they go as one prompt when the turn ends with
     * end_turn, or join it with Send now ([steering]).
     */
    val queue: List<ExternalQueued> = emptyList(),
    /**
     * The queue doesn't go by itself: the turn was stopped, failed, refused, hit a limit or the agent ended, or Locus
     * restarted. The dock says how many weren't sent, with Send and Discard.
     */
    val queueHeld: Boolean = false,
    /** How the running agent takes a message mid-turn; [ExternalSteering.NONE] when it doesn't (or isn't running). */
    val steering: ExternalSteering = ExternalSteering.NONE,
    /**
     * The turn the SSH connection dropped in ([ExternalReconnect]): never sent again by itself. Its banner offers Send
     * again once the session is open; any new message from the user clears it.
     */
    val cutOff: ExternalCutOff? = null,
    /**
     * A turn runs on the machine while the connection to it is down: the agent goes on, and Locus attaches again by itself
     * ([KeptLink.away]). The phase stays [ExternalPhase.Working].
     */
    val away: Boolean = false,
    /** The agent lacks the mode that works on the phone ([PhoneModes]): its commands fail in every mode but full access. */
    val modeTrouble: ModeTrouble? = null,
    /** The agent takes text about where it runs, but refused what Locus sent when this session opened ([AgentBriefs]). */
    val briefRefused: Boolean = false,
) {
    val working: Boolean get() = phase is ExternalPhase.Working

    /** The agent is stopped without a problem, and nothing waits: no message, question or banner that only this holds. */
    internal val stored: Boolean
        get() = phase == ExternalPhase.Offline() && listOfNotNull(queued, unsent, failed, cutOff).isEmpty() &&
            queue.isEmpty() && permissions.isEmpty() && questions.isEmpty()

    /** Locus is reconnecting by itself after the SSH connection dropped ([ExternalPhase.Connecting.Step.RECONNECTING]). */
    val reconnecting: Boolean get() = (phase as? ExternalPhase.Connecting)?.step == ExternalPhase.Connecting.Step.RECONNECTING

    /**
     * Send now can steer: a turn runs, the agent takes steering, and it isn't asking anything (steering into a pending
     * permission or question wedged an agent, t3code #44729): then Send now stops the turn and sends instead.
     */
    val canSteer: Boolean
        get() = working && steering != ExternalSteering.NONE && permissions.isEmpty() && checking == 0 && questions.none { it.waiting } && (phase as? ExternalPhase.Working)?.stopping != true

    /** Whether Send now steers [queued] into the turn ([canSteer]; Kiro takes text only), rather than Stop & send. */
    fun steers(queued: ExternalQueued): Boolean = canSteer && (steering == ExternalSteering.STEERING || queued.blocks.isEmpty())
    val connecting: Boolean get() = phase is ExternalPhase.Connecting

    /** The agent's modes as their own control: only when no option has the mode category (options supersede modes). */
    val modePicker: AcpModes? get() = modes?.takeIf { m -> m.available.size > 1 && options.none { it.category == AcpConfigOption.MODE } }
}

/** A message that wasn't sent ([ExternalChatState.unsent]): its bubbles, the user's words, and what goes with them. */
data class ExternalUnsent(
    /** Every bubble in it: a message sent after one that didn't go joins it. */
    val keys: List<String>,
    /** What the user wrote, the bubbles' texts in order: Discard gives this back. */
    val text: String,
    /** Locus's note that goes before it (the user undid some of the agent's writes); never shown, never doubled. */
    val preface: String? = null,
    val blocks: List<AcpPromptBlock> = emptyList(),
) {
    /** What goes to the agent: the note, then the user's words. */
    val wire: String get() = listOfNotNull(preface, text.takeIf { it.isNotEmpty() }).joinToString("\n\n")

    /** [next] after this one: both bubbles, both texts, the notes once each, all the files. */
    fun then(next: ExternalUnsent): ExternalUnsent = ExternalUnsent(
        keys + next.keys,
        listOf(text, next.text).filter { it.isNotEmpty() }.joinToString("\n\n"),
        listOfNotNull(preface, next.preface).distinct().joinToString("\n\n").ifEmpty { null },
        blocks + next.blocks,
    )

    companion object {
        /** The messages [transcript] marks not sent, as one (their files aren't kept across a restart). */
        fun of(transcript: ExternalTranscript): ExternalUnsent? {
            val users = transcript.items.filterIsInstance<ExternalItem.User>().filter { it.notSent }
            return if (users.isEmpty()) null else ExternalUnsent(users.map { it.key }, users.map { it.text }.filter { it.isNotEmpty() }.joinToString("\n\n"))
        }
    }
}

/**
 * The message whose turn the connection dropped in, as the user sent it: [text] (their words, without Locus's note),
 * its files and pictures as they went ([blocks]) and as its bubble shows them ([attachments]). Send again sends it as
 * a new message.
 */
data class ExternalCutOff(val text: String, val blocks: List<AcpPromptBlock> = emptyList(), val attachments: List<ExternalAttachment> = emptyList())

/**
 * A turn the agent refused with an error ([message], as it wrote it, links included); Retry sends [prompt] and [blocks] again.
 * [limit]: for a used-up quota, a spending limit or a rate limit ([AgentLimitErrors]).
 */
data class ExternalFailure(val message: String, val prompt: String, val blocks: List<AcpPromptBlock> = emptyList(), val limit: Boolean = false) {
    /** The first web link in the agent's message (a support page, say), for Open link. */
    val link: String? get() = LINK.find(message)?.value?.trimEnd('.', ',', ';', ':', ')', ']', '}', '!', '?', '\'', '"')

    companion object {
        private val LINK = Regex("""https?://[^\s"'<>()]+""")
        private val REQUEST_ID = Regex("""\s*[(\[]?\s*(?:request|trace|correlation)[ _-]?id\s*[:=]\s*[\w-]+\s*[)\]]?\.?""", RegexOption.IGNORE_CASE)
        private val UUID = Regex("""\s*[(\[]?\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b[)\]]?""")

        /** The agent's error as a person reads it: request and trace ids (support-only noise) taken out. */
        fun readable(message: String): String = message.replace(REQUEST_ID, "").replace(UUID, "").trim()
    }
}

/** An update that goes into the transcript, not the mode switcher, the commands or the options. */
internal val AcpUpdate.shown: Boolean
    get() = this !is AcpUpdate.ModeChanged && this !is AcpUpdate.Commands && this !is AcpUpdate.ConfigOptions

/** The agent's own work on a prompt: its words, thoughts, files, steps and plan, not what it says of the session. */
internal val AcpUpdate.work: Boolean
    get() = when (this) {
        is AcpUpdate.AgentText, is AcpUpdate.AgentFile, is AcpUpdate.Thought, is AcpUpdate.ToolCall, is AcpUpdate.ToolCallUpdate, is AcpUpdate.Plan -> true
        else -> false
    }

/** The chat after the agent's [update]: its mode, commands or options, or the transcript ([shown]). */
internal fun ExternalChatState.with(update: AcpUpdate): ExternalChatState = when (update) {
    is AcpUpdate.ModeChanged -> copy(modes = modes?.with(update.modeId))
    is AcpUpdate.Commands -> copy(commands = update.commands)
    is AcpUpdate.ConfigOptions -> copy(options = update.options)
    else -> copy(transcript = transcript.apply(update))
}

/** The chat after its agent ended by itself with [problem]: said in the transcript ([detail]: how it ended), unless nothing was written yet. */
internal fun ExternalChatState.endedWith(problem: ExternalProblem, detail: String?): ExternalChatState = copy(
    phase = ExternalPhase.Offline(problem),
    transcript = if (transcript.items.isEmpty()) transcript else transcript.settle().notice(ExternalItem.Notice.Kind.ENDED, detail),
)
