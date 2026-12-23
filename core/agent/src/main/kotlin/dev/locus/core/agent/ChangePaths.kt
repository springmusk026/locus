package dev.locus.core.agent

import dev.locus.core.model.ConnectedFolders

/**
 * Which changed paths can make a test, build or check run out of date ([StaleChecks]), by the path alone: files in
 * the folder the run covers that the program reads. Reports, notes and what builds leave behind don't. The table in
 * docs/design/task-receipt.md ("When a result is out of date") lists the same names.
 */
internal object ChangePaths {
    /** Folders builds, test runners and package managers fill: a command's change under one is its output. */
    private val OUTPUT_DIRS = setOf(
        "build", "dist", "out", "target", "coverage", "htmlcov", ".nyc_output", "test-results", "surefire-reports",
        ".next", ".nuxt", ".svelte-kit", ".turbo", ".parcel-cache", ".cache", "__pycache__", ".pytest_cache", ".mypy_cache",
        ".ruff_cache", ".tox", "node_modules", ".venv", "venv", ".gradle",
    )
    private val OUTPUT_EXTENSIONS = setOf("log", "pyc", "pyo")
    private val OUTPUT_NAMES = Regex(
        "\\.coverage(\\..*)?|coverage\\.xml|lcov\\.info|\\.eslintcache|.*\\.tsbuildinfo|(junit|TEST-|test-results?|test-report).*\\.xml",
        RegexOption.IGNORE_CASE,
    )

    /** Documents: a change to one is a note or a report, not code. */
    private val DOCUMENTS = setOf("md", "markdown", "rst", "adoc", "txt", "pdf", "docx", "log")

    /** Documents a build reads all the same. */
    private val MANIFESTS = Regex("requirements.*\\.txt|constraints.*\\.txt|CMakeLists\\.txt", RegexOption.IGNORE_CASE)

    /** A folder with one of these names holds what the program reads: a document in it is input (a fixture, a post). */
    private val INPUT_DIRS = setOf(
        "src", "app", "lib", "test", "tests", "spec", "__tests__", "testdata", "fixtures", "__fixtures__", "resources", "res",
        "assets", "content", "posts", "pages", "templates", "prompts",
    )
    private val REPORT_DIRS = setOf("report", "reports")
    private val REPORT_EXTENSIONS = setOf("html", "csv", "json", "xml", "svg", "png")

    /**
     * Whether a change to [path] can make a run out of date: it's inside what the run covers (the project's folder in
     * a project chat, else the top-level folder the run ran in, [runFolder], or the whole workspace but connected
     * folders when it ran at the root), it isn't a note or report, nor what a command left in an output folder
     * ([byCommand]), and it isn't one of [ignored] (a research report). Folder names are read inside what the run
     * covers, so a project called `app` doesn't make its notes program input.
     */
    fun matters(path: String, projectFolder: String?, runFolder: String?, ignored: Set<String> = emptySet(), byCommand: Boolean = false): Boolean {
        // A run in a connected folder covers that folder, in a project chat too.
        val inConnected = runFolder?.startsWith(ConnectedFolders.PREFIX + "/") == true
        val covered = if (inConnected) runFolder else projectFolder ?: runFolder
        val inner = covered?.let { path.removePrefix("$it/") } ?: path
        val left = isNote(inner) || byCommand && isOutput(inner)
        return inside(path, covered) && !left && ignored.none { path == it || path.endsWith("/$it") }
    }

    /** A file builds and test runs make: under an output or cache folder, a log, compiled Python, a coverage or JUnit file. */
    fun isOutput(path: String): Boolean {
        val name = name(path)
        return folders(path).any { it in OUTPUT_DIRS } || extension(name) in OUTPUT_EXTENSIONS || OUTPUT_NAMES.matches(name)
    }

    /** A document that isn't program input, or a report's file (`reports/coverage.html`). */
    fun isNote(path: String): Boolean {
        val name = name(path)
        val ext = extension(name)
        val input = folders(path).any { it in INPUT_DIRS }
        val document = ext in DOCUMENTS && !MANIFESTS.matches(name)
        val report = ext in REPORT_EXTENSIONS && folders(path).any { it in REPORT_DIRS }
        return !input && (document || report)
    }

    private fun inside(path: String, folder: String?): Boolean =
        if (folder != null) path.startsWith("$folder/") else !path.startsWith(ConnectedFolders.PREFIX + "/")

    private fun name(path: String) = path.substringAfterLast('/')

    private fun folders(path: String) = path.split('/').dropLast(1)

    private fun extension(name: String) = name.substringAfterLast('.', "").lowercase()
}
