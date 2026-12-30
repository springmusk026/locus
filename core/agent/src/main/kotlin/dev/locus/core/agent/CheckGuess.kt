package dev.locus.core.agent

import dev.locus.core.model.Verification

/** Guesses from a command's text whether it may have tested something, where its result doesn't say ([TaskChecks]). */
internal object CheckGuess {
    /** A command inside another: what it runs isn't read. */
    private val SUBSHELL = Regex("\\$\\(|`")

    /** Programs that copy, fetch or change files, and run nothing of the project's. */
    private val FILE_WORK = setOf(
        "mkdir", "cp", "mv", "rm", "rmdir", "touch", "chmod", "ln", "sed", "awk", "tar", "zip", "unzip", "gzip", "gunzip", "curl", "wget", "tee",
        "cat", "printf", "echo", "sort", "sleep", "kill", "pkill", "apk", "apt", "apt-get", "pip", "pip3",
    )
    private val PACKAGES = setOf("npm", "pnpm", "yarn", "bun", "cargo", "go")

    /** What a package manager does besides running the project's scripts, and the scripts that only serve it. */
    private val PACKAGE_WORK = setOf("install", "i", "ci", "add", "remove", "uninstall", "update", "init", "fetch", "get", "mod", "fmt", "dev", "start", "serve", "preview")

    /**
     * Whether the command may have tested, built or checked something, as far as its text says: it names a check, or runs
     * something whose work Locus doesn't know (a script of the project's own). Reads, git and installs don't.
     */
    fun mayCheck(command: String): Boolean =
        SUBSHELL.containsMatchIn(command) || CommandSteps.split(command).any { Verification.detect(it.text) != null || !(CommandSteps.harmless(it) || otherWork(it.text)) }

    private fun otherWork(step: String): Boolean {
        val words = step.replace(CommandSteps.LEADING_ENV, "").split(CommandSteps.WHITESPACE).filter { it.isNotEmpty() && !it.startsWith("-") }
        val program = words.firstOrNull()?.substringAfterLast('/')
        val verb = if (words.getOrNull(1) == "run") words.getOrNull(2) else words.getOrNull(1)
        return when (program) {
            in FILE_WORK -> true
            "git" -> verb != "bisect"
            in PACKAGES -> verb in PACKAGE_WORK
            else -> false
        }
    }
}
