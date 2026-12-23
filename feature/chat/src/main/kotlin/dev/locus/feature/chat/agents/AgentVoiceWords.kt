package dev.locus.feature.chat.agents

import android.content.res.Resources
import dev.locus.core.agent.SecretScrubber
import dev.locus.core.data.acp.AcpToolKind
import dev.locus.feature.chat.R
import dev.locus.feature.chat.SpeechSecrets
import dev.locus.feature.chat.voice.VoiceWords

/**
 * What voice mode says in a coding agent's chat beyond its own words ([VoiceWords]), in the app's language
 * (docs/design/localization.md, "Voice mode"). The defaults are the English the tests compare; [agentVoiceWords]
 * builds them from the module's strings. Templates take the agent's name as `%1$s`.
 */
internal data class AgentVoiceWords(
    // What the agent is doing, by its running tool's kind (never its title or arguments).
    val starting: String = "Starting %1\$s",
    val reconnecting: String = "Reconnecting to %1\$s",
    val reading: String = "Reading files",
    val deleting: String = "Deleting files",
    val moving: String = "Moving files",
    val searching: String = "Searching",
    val running: String = "Running a command",
    val thinking: String = "Thinking",
    val fetching: String = "Reading a page",
    val switching: String = "Changing mode",
    val working: String = "Working",
    val editing: (Int) -> String = { n -> if (n == 1) "Editing a file" else "Editing $n files" },
    // After the reply.
    val changedFiles: (Int) -> String = { n -> if (n == 1) "It changed a file; it's on the screen." else "It changed $n files; they're on the screen." },
    val codeOnScreen: String = "There's code on the screen.",
    // How a turn ended without a reply.
    val stopped: String = "Stopped.",
    val stoppedHeld: String = "Stopped. What you said meanwhile wasn't sent; it goes with your next message.",
    val refused: String = "%1\$s refused to go on.",
    val limit: String = "%1\$s hit its limit before it finished.",
    val failed: String = "%1\$s couldn't finish. %2\$s",
    val failedPlain: String = "%1\$s couldn't finish.",
    val dropped: String = "The connection dropped during this turn. Check it in the chat before you send it again.",
    // Voice mode's own lines with the agent's name (VoiceWords' are Locus's).
    val noteAck: String = "Got it. %1\$s gets that when it's done.",
    val didNotStart: String = "%1\$s didn't start on that.",
    // A permission: allowing always takes a tap.
    val asksRun: String = "%1\$s asks to run: %2\$s",
    val asksEdit: String = "%1\$s asks to edit %2\$s",
    val asksDelete: String = "%1\$s asks to delete %2\$s",
    val asksMove: String = "%1\$s asks to move %2\$s",
    val asksRead: String = "%1\$s asks to read %2\$s",
    val asksSearch: String = "%1\$s asks to search: %2\$s",
    val asksFetch: String = "%1\$s asks to open %2\$s",
    val asksOther: String = "%1\$s asks: %2\$s",
    val locusAsks: String = "Locus asks before changing %1\$s's settings: %2\$s",
    /** The refusing word comes first, so the prompt's own last words coming back through the microphone aren't a no. */
    val permissionTail: String = "To refuse, say no. Allowing needs a tap on the screen.",
    val permissionReason: String = "Allowing needs a tap. Choose on the card below.",
    // A question: a spoken answer is filled in, Send is a tap.
    val questionAsks: String = "%1\$s asks: %2\$s",
    val questionSay: String = "Say your answer, then tap Send.",
    val questionTap: String = "Answer it on the screen.",
    val linkAsks: String = "%1\$s asks you to open a link. It's on the screen.",
    val secretAsks: String = "%1\$s asks for a password, token or key. Enter it on the screen; voice doesn't take it.",
    /** A question that may ask for one (SecretLevel.MAYBE) and would take a typed answer. */
    val maybeSecretAsks: String = "%1\$s asks something that may be a password or key. Answer it on the screen; voice doesn't take it.",
    val fillReason: String = "Check the answer on the card, then tap Send.",
    val tapReason: String = "Answer on the card below.",
    // Why the agent can't take a message.
    val signIn: String = "%1\$s isn't signed in. Go back to the chat to sign in.",
    val linuxMissing: String = "Locus's Linux isn't set up, so %1\$s can't start. Set it up from the chat.",
    val notInstalled: String = "%1\$s isn't installed. Install it from the chat.",
    val badSystemCall: String = "%1\$s can't run on this phone. Run it on a computer instead.",
    val version: String = "%1\$s speaks a different protocol version, so Locus can't talk to it.",
    val ended: String = "%1\$s's program ended. Reconnect to start it again.",
    val timedOut: String = "%1\$s didn't answer in time. Reconnect to try again.",
    val sshFailed: String = "Couldn't reach the computer %1\$s runs on. Reconnect to try again.",
    val sshDropped: String = "The connection to %1\$s's computer dropped. Reconnect to try again.",
    val sshAway: String = "%1\$s's computer can't be reached. It may still be working there. Reconnect to try again.",
    val stoppedWithError: String = "%1\$s stopped with an error. Reconnect to start it again.",
    /** What a credential in what's said becomes ([scrub]). */
    val secret: String = "a secret",
    /** What an address in what's said back becomes (SpeechText.LINK's word). */
    val link: String = "link",
    /** Choices picked by their number, in the app's language and English. */
    val choices: ChoiceWords = ChoiceWords(),
) {
    /**
     * [text] with every credential Locus recognises said as [secret]: [SecretScrubber]'s patterns and what only matters
     * for speech ([SpeechSecrets]). Never read aloud.
     */
    fun scrub(text: String): String = SpeechSecrets.clean(text, secret)

    /** What a tool of [kind] is doing, [files]: how many this turn's edits touch. */
    fun activity(kind: AcpToolKind, files: Int): String = when (kind) {
        AcpToolKind.READ -> reading
        AcpToolKind.EDIT -> editing(files.coerceAtLeast(1))
        AcpToolKind.DELETE -> deleting
        AcpToolKind.MOVE -> moving
        AcpToolKind.SEARCH -> searching
        AcpToolKind.EXECUTE -> running
        AcpToolKind.THINK -> thinking
        AcpToolKind.FETCH -> fetching
        AcpToolKind.SWITCH_MODE -> switching
        AcpToolKind.OTHER -> working
    }

    /** What a permission for a tool of [kind] asks, as a template of the agent's name and the call's title. */
    fun asks(kind: AcpToolKind): String = when (kind) {
        AcpToolKind.EXECUTE -> asksRun
        AcpToolKind.EDIT -> asksEdit
        AcpToolKind.DELETE -> asksDelete
        AcpToolKind.MOVE -> asksMove
        AcpToolKind.READ -> asksRead
        AcpToolKind.SEARCH -> asksSearch
        AcpToolKind.FETCH -> asksFetch
        AcpToolKind.THINK, AcpToolKind.SWITCH_MODE, AcpToolKind.OTHER -> asksOther
    }

    /** [template] with [values] in place of `%1$s`, `%2$s`, as a string resource is formatted. */
    fun fill(template: String, vararg values: Any): String = String.format(java.util.Locale.ROOT, template, *values)

    /** [words] with the lines that name the agent naming [agentName] instead of Locus. */
    fun session(words: VoiceWords, agentName: String): VoiceWords =
        words.copy(noteAck = words.fill(noteAck, agentName), didNotStart = words.fill(didNotStart, agentName))
}

/** [AgentVoiceWords] in the language of [resources]. */
internal fun agentVoiceWords(resources: Resources): AgentVoiceWords =
    doingWords(resources).let { askWords(resources, it) }.let { blockWords(resources, it) }.copy(
        secret = resources.getString(R.string.agent_voice_secret),
        link = resources.getString(R.string.chat_speech_link),
        choices = ChoiceWords() + ChoiceWords(
            numbers = ChoiceWords.positions(resources.getString(R.string.agent_voice_choice_numbers)),
            ordinals = ChoiceWords.positions(resources.getString(R.string.agent_voice_choice_ordinals)),
            fillers = ChoiceWords.words(resources.getString(R.string.agent_voice_choice_fillers)),
            negators = ChoiceWords.words(resources.getString(R.string.chat_voice_answer_negators)),
        ),
    )

/** What the agent is doing, after the reply, and how a turn ended. */
private fun doingWords(resources: Resources): AgentVoiceWords {
    fun s(id: Int) = resources.getString(id)
    return AgentVoiceWords(
        starting = s(R.string.agent_voice_starting),
        reconnecting = s(R.string.agent_voice_reconnecting),
        reading = s(R.string.agent_voice_reading),
        deleting = s(R.string.agent_voice_deleting),
        moving = s(R.string.agent_voice_moving),
        searching = s(R.string.agent_voice_searching),
        running = s(R.string.agent_voice_running),
        thinking = s(R.string.agent_voice_thinking),
        fetching = s(R.string.agent_voice_fetching),
        switching = s(R.string.agent_voice_switching),
        working = s(R.string.agent_voice_working),
        editing = { n -> resources.getQuantityString(R.plurals.agent_voice_editing, n, n) },
        changedFiles = { n -> resources.getQuantityString(R.plurals.agent_voice_changed_files, n, n) },
        codeOnScreen = s(R.string.agent_voice_code_on_screen),
        stopped = s(R.string.agent_voice_stopped),
        stoppedHeld = s(R.string.agent_voice_stopped_held),
        refused = s(R.string.agent_voice_refused),
        limit = s(R.string.agent_voice_limit),
        failed = s(R.string.agent_voice_failed),
        failedPlain = s(R.string.agent_voice_failed_plain),
        dropped = s(R.string.agent_voice_dropped),
        noteAck = s(R.string.agent_voice_note_ack),
        didNotStart = s(R.string.agent_voice_did_not_start),
    )
}

/** Permissions and questions. */
private fun askWords(resources: Resources, words: AgentVoiceWords): AgentVoiceWords {
    fun s(id: Int) = resources.getString(id)
    return words.copy(
        asksRun = s(R.string.agent_voice_asks_run),
        asksEdit = s(R.string.agent_voice_asks_edit),
        asksDelete = s(R.string.agent_voice_asks_delete),
        asksMove = s(R.string.agent_voice_asks_move),
        asksRead = s(R.string.agent_voice_asks_read),
        asksSearch = s(R.string.agent_voice_asks_search),
        asksFetch = s(R.string.agent_voice_asks_fetch),
        asksOther = s(R.string.agent_voice_asks_other),
        locusAsks = s(R.string.agent_voice_locus_asks),
        permissionTail = s(R.string.agent_voice_permission_tail),
        permissionReason = s(R.string.agent_voice_permission_reason),
        questionAsks = s(R.string.agent_voice_question_asks),
        questionSay = s(R.string.agent_voice_question_say),
        questionTap = s(R.string.agent_voice_question_tap),
        linkAsks = s(R.string.agent_voice_link_asks),
        secretAsks = s(R.string.agent_voice_secret_asks),
        maybeSecretAsks = s(R.string.agent_voice_maybe_secret_asks),
        fillReason = s(R.string.agent_voice_fill_reason),
        tapReason = s(R.string.agent_voice_tap_reason),
    )
}

/** Why the agent can't take a message. */
private fun blockWords(resources: Resources, words: AgentVoiceWords): AgentVoiceWords {
    fun s(id: Int) = resources.getString(id)
    return words.copy(
        signIn = s(R.string.agent_voice_sign_in),
        linuxMissing = s(R.string.agent_voice_linux_missing),
        notInstalled = s(R.string.agent_voice_not_installed),
        badSystemCall = s(R.string.agent_voice_bad_system_call),
        version = s(R.string.agent_voice_version),
        ended = s(R.string.agent_voice_ended),
        timedOut = s(R.string.agent_voice_timed_out),
        sshFailed = s(R.string.agent_voice_ssh_failed),
        sshDropped = s(R.string.agent_voice_ssh_dropped),
        sshAway = s(R.string.agent_voice_ssh_away),
        stoppedWithError = s(R.string.agent_voice_stopped_with_error),
    )
}
