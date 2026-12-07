package dev.locus.core.model

/**
 * The git and GitHub tools added after tool discovery shipped (docs/design/coding-harness.md, "Fourth round"):
 * undoing one file to its last commit, and opening and checking pull requests. All are discovery-only, so
 * chats made before them keep their tool lists and cached prefixes.
 */
object GitTools {
    /** Puts one file back to how it is in the last commit (HEAD), discarding its uncommitted changes. */
    const val RESTORE_FILE = "git_restore_file"

    /** Opens a pull request on GitHub from a branch that is already there. */
    const val GITHUB_CREATE_PR = "github_create_pr"

    /** Lists a repository's pull requests, or shows one with its checks. */
    const val GITHUB_PR = "github_pr"

    val ALL: Set<String> = setOf(RESTORE_FILE, GITHUB_CREATE_PR, GITHUB_PR)
}
