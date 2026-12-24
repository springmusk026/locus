package dev.locus.core.data.acp

/**
 * What a vendor's login command has asked for so far, read from its output
 * (docs/design/external-agents.md, "Signing in"). [url] is the page to open; [code] a one-time code to
 * type there (device flow); [wantsCode] the command waits for a code pasted back from the page.
 */
data class LoginPrompt(
    val url: String? = null,
    val code: String? = null,
    val wantsCode: Boolean = false,
    /** A yes/no question the command is waiting on (e.g. Copilot asking to keep its token in a plain file), as printed. */
    val question: String? = null,
) {
    val flow: Flow?
        get() = when {
            url == null -> null
            code != null -> Flow.DEVICE_CODE
            wantsCode -> Flow.PASTE_CODE
            else -> Flow.BROWSER
        }

    enum class Flow {
        /** Open the page, type the code shown; the command finishes by itself. */
        DEVICE_CODE,

        /** Open the page; it sends the browser back to the command's own server on 127.0.0.1. */
        BROWSER,

        /** Open the page; it shows a code to paste back into the command. */
        PASTE_CODE,
    }
}

/**
 * Reads login prompts out of a CLI's output. Tolerant on purpose: each vendor words it differently and
 * may change it, so this looks for an https link, a code-shaped token next to the word "code", and a
 * "paste/enter the code" prompt, rather than for exact sentences. Terminal colours and cursor moves are
 * stripped first. What it can't read leaves the user with the terminal.
 */
object LoginOutput {
    /** An OSC 8 hyperlink's opening: its target is kept (Claude Code prints its sign-in link as one). */
    private val OSC8 = Regex("""\u001B\]8;[^;\u0007\u001B]*;([^\u0007\u001B]*)(?:\u0007|\u001B\\)""")

    /** CSI (colours, cursor moves), OSC (titles, links; ended by BEL or ST), and lone two-byte escapes. */
    private val ESCAPES = Regex("""\u001B\[[0-?]*[ -/]*[@-~]|\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)|\u001B[@-Z\\-_]""")
    private val URL = Regex("""https://[^\s"'<>`\u0000-\u001F]+""")
    private val TRAILING = charArrayOf('.', ',', ';', ':', ')', ']', '}', '!', '?', '\'', '"')

    /** A device code: two groups of 4–5 capitals or digits joined by a dash (ABCD-EFGH, 1A2B-3C4D, WDJB-MJHT). */
    private val CODE = Regex("""(?<![A-Za-z0-9-])([A-Z0-9]{4,5}-[A-Z0-9]{4,5})(?![A-Za-z0-9-])""")
    private val CODE_WORD = Regex("""\bcode\b""", RegexOption.IGNORE_CASE)

    /** A prompt for a code to be pasted or typed into the command ("Paste code here if prompted >", "Enter the authorization code:"). */
    private val PASTE = Regex("""\b(paste|enter|input|type)\b.{0,40}\b(code|token)\b|authorization code\s*[:>]""", RegexOption.IGNORE_CASE)
    /** A yes/no prompt: "(y/N)", "[Y/n]", "(yes/no)". */
    private val YES_NO = Regex("""[(\[]\s*(y|yes)\s*/\s*(n|no)\s*[)\]]""", RegexOption.IGNORE_CASE)
    private val LINK_WORDS = Regex("""\b(open|visit|go to|navigate|browser|sign[ -]?in|log[ -]?in|authori[sz]e|authenticate|url|link)\b""", RegexOption.IGNORE_CASE)

    /** The output as plain lines: escapes removed, carriage returns read as line ends. */
    fun clean(raw: String): String = raw
        .replace(OSC8) { m -> m.groupValues[1].let { if (it.isEmpty()) "" else "$it " } }
        .replace(ESCAPES, "")
        .replace("\r\n", "\n")
        .replace('\r', '\n')

    /** Words a CLI uses when a pasted code wasn't taken ("That code wasn't accepted", "Invalid code", "Failed to authenticate … Retrying"). */
    private val REFUSED = Regex("""invalid|wasn'?t accepted|not accepted|doesn'?t look like|failed|error|try again|retrying|expired""", RegexOption.IGNORE_CASE)

    /** Whether [since] (output printed after a code was pasted) says the code was refused. */
    fun refused(since: String): Boolean = REFUSED.containsMatchIn(clean(since))

    /** A login that won't run because there's a sign-in already ("Already logged in, please logout … first"). */
    private val ALREADY = Regex("""\balready\s+(logged|signed)\s+in\b|\balready\s+authenticated\b""", RegexOption.IGNORE_CASE)

    /** Whether the login's output says it is signed in already. */
    fun alreadySignedIn(output: String): Boolean = ALREADY.containsMatchIn(clean(output))

    private val CRASH = Regex("""(?:terminated|killed) by signal (SIG[A-Z0-9]+)|\b(Aborted|Segmentation fault|Bad system call)\b""")
    private val CRASH_NAMES = mapOf("Aborted" to "SIGABRT", "Segmentation fault" to "SIGSEGV", "Bad system call" to "SIGSYS")
    private val ERROR_LINE = Regex("""\b(error|fatal|failed|failure|exception|denied|not found|unable|cannot|can'?t)\b""", RegexOption.IGNORE_CASE)
    private const val HEADLINE_CHARS = 200

    /** The signal a crashed login died of ("terminated by signal SIGABRT", "Aborted"), or null. */
    fun crashSignal(output: String): String? = CRASH.find(clean(output))?.let { m -> m.groupValues[1].ifEmpty { CRASH_NAMES[m.groupValues[2]] } }

    /**
     * One line that says why a login failed, for the sheet's banner: the first that reads as an error (a stack
     * trace's own frames skipped), else the last line. The whole output stays in the sheet's output box.
     */
    fun headline(output: String): String {
        val lines = clean(output).lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("at ") && !AgentOutput.isNoise(it) }
        return (lines.firstOrNull { ERROR_LINE.containsMatchIn(it) } ?: lines.lastOrNull()).orEmpty().take(HEADLINE_CHARS)
    }

    fun read(raw: String): LoginPrompt {
        val lines = clean(raw).lines()
        val url = pickUrl(lines)
        val code = pickCode(lines)
        // A device code already answers "enter this code": the prompt is for the web page, not for Locus.
        // Links are left out: their query strings say things like "response_type=code".
        val wantsCode = code == null && lines.any { PASTE.containsMatchIn(it.replace(URL, " ")) }
        // Only when it's the last thing printed: a question already answered scrolls up.
        val question = lines.lastOrNull { it.isNotBlank() }?.trim()?.takeIf { YES_NO.containsMatchIn(it) }
        return LoginPrompt(url, code, wantsCode, question)
    }

    /** The newest link that the text around it presents as one to open; else the newest link at all. */
    private fun pickUrl(lines: List<String>): String? {
        var any: String? = null
        var preferred: String? = null
        lines.forEachIndexed { i, line ->
            URL.findAll(line).forEach { m ->
                val url = m.value.trimEnd(*TRAILING)
                if (url.length <= "https://".length) return@forEach
                any = url
                val context = line + " " + lines.getOrNull(i - 1).orEmpty() + " " + lines.getOrNull(i - 2).orEmpty()
                if (LINK_WORDS.containsMatchIn(context)) preferred = url
            }
        }
        return preferred ?: any
    }

    /** The newest code-shaped token on a line that mentions a code or right under one. */
    private fun pickCode(lines: List<String>): String? {
        var found: String? = null
        lines.forEachIndexed { i, line ->
            val nearby = CODE_WORD.containsMatchIn(line) || (1..2).any { back -> lines.getOrNull(i - back)?.let(CODE_WORD::containsMatchIn) == true }
            if (!nearby) return@forEachIndexed
            CODE.findAll(line.replace(URL, " ")).lastOrNull()?.let { found = it.groupValues[1] }
        }
        return found
    }
}

/** An agent's own output (its stderr) as the chat shows it when the agent stopped. */
object AgentOutput {
    /**
     * Lines an agent prints on every start that say nothing about why it stopped. Kiro warns about root on
     * every start (Locus's Linux runs as a stand-in root); its install turns that off, but one installed
     * before still says it. Android's linker warns that its generated configuration isn't there, which a program built
     * for Android runs without ([dev.locus.core.linux.AndroidPrograms]); on stderr (AOSP linker_globals.h, `DL_WARN`).
     */
    private val NOISE = listOf(
        Regex("""^Warning: Kiro CLI is running as root\b"""),
        Regex("""^Hide this warning: kiro-cli settings app\.warnOnElevatedPrivileges false$"""),
        Regex("""^WARNING: linker: Warning: failed to find generated linker configuration\b"""),
    )

    /** [line] is one of those start-up warnings. */
    fun isNoise(line: String): Boolean = NOISE.any { it.containsMatchIn(line.trim()) }

    /** The last [lines] lines worth reading: colours removed, blank lines and known start-up warnings left out. */
    fun lastWords(stderr: String, lines: Int = LAST_LINES): String = LoginOutput.clean(stderr).lines()
        .map { it.trimEnd() }
        .filter { line -> line.isNotBlank() && !isNoise(line) }
        .takeLast(lines)
        .joinToString("\n")

    private const val LAST_LINES = 6
}
