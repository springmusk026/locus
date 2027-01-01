package dev.locus.core.designsystem

import java.io.File
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps the borders between modules where they were decided (docs/ARCHITECTURE.md, "Module borders"), against
 * module-borders.txt: which module may depend on which and how (`api` hands a module on to everything above it),
 * and which code may use a library that has a wrapper. A new edge or a new user of such a library fails until the
 * list is changed in the same pull request. Like the other repository guards here, it reads every module's files.
 */
class ModuleBorderTest {

    private val root: File = findRoot()
    private val allowed = ModuleBorders.parse(File(root, "core/designsystem/module-borders.txt").readText())

    @Test
    fun modulesDependOnlyOnWhatTheListAllows() {
        val edges = buildFiles().flatMap { (module, file) -> ModuleBorders.edges(module, file.readText()) }.toSet()
        assertTrue(edges.size > MIN_EDGES, "found only ${edges.size} edges under $root")
        assertNone((edges - allowed.edges).map { it.line }, "New dependencies between modules. If one is meant, add its line to module-borders.txt and say why in the pull request")
        assertNone((allowed.edges - edges).map { it.line }, "Dependencies that are gone: remove their lines from module-borders.txt")
        assertNone(edges.filter(ModuleBorders::isNeverAllowed).map { it.line }, "core never depends on a feature or the app, nor a feature on another feature, listed or not")
    }

    @Test
    fun everyDependencyOnAModuleIsRead() {
        val unread = buildFiles().flatMap { (module, file) -> ModuleBorders.unread(file.readText()).map { "$module: $it" } }
        assertNone(unread, "Dependencies on a module in a form this test can't read; write them as implementation(projects.core.model)")
    }

    @Test
    fun wrappedLibrariesStayBehindTheirWrapper() {
        val users = ModuleBorders.libraryUsers(root, allowed.libraries.map { it.library }.toSet())
        assertNone(
            users.mapNotNull { (at, files) ->
                val limit = allowed.libraries.firstOrNull { it.library == at.first && it.folder == at.second }
                if (limit != null && files <= limit.files) null else "${at.first} in ${at.second}: $files files (allowed ${limit?.files ?: 0})"
            },
            "Use the library through its wrapper instead; module-borders.txt lists the folders that may import it",
        )
        val fewer = allowed.libraries.filter { it.files != Int.MAX_VALUE && (users[it.library to it.folder] ?: 0) < it.files }
        assertNone(fewer.map { "${it.library} in ${it.folder}: ${users[it.library to it.folder] ?: 0}, listed ${it.files}" }, "Fewer files use the library now: lower the number in module-borders.txt")
    }

    private fun assertNone(found: List<String>, message: String) =
        assertTrue(found.isEmpty(), "$message:\n" + found.sorted().joinToString("\n") { "  $it" })

    /** Module name → build file; the convention plugins, which add dependencies too, by their class name. */
    private fun buildFiles(): List<Pair<String, File>> {
        val modules = root.walkTopDown().maxDepth(MODULE_DEPTH)
            .onEnter { it == root || it.name != "build" && it.name != "build-logic" && !it.name.startsWith(".") }
            .filter { it.name == "build.gradle.kts" && it.parentFile != root }
            .map { it.parentFile.relativeTo(root).invariantSeparatorsPath.replace('/', ':') to it }
        val plugins = File(root, "build-logic/convention/src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.map { it.nameWithoutExtension to it }
        return (modules + plugins).toList()
    }

    private fun findRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        return dir ?: error("no settings.gradle.kts above ${File("").absolutePath}")
    }

    private companion object {
        /** The root, its groups (core, feature) and their modules, and the files in them. */
        const val MODULE_DEPTH = 3

        /** Fewer than this means the files weren't found, not that the modules came apart. */
        const val MIN_EDGES = 50
    }
}

/** The reading behind [ModuleBorderTest], apart from it so it can be checked on strings ([ModuleBorderRulesTest]). */
internal object ModuleBorders {

    /** [from] has [configuration]`(`[to]`)`; modules without the leading colon. */
    data class Edge(val from: String, val configuration: String, val to: String) {
        val line get() = "$from $configuration $to"
    }

    /** Up to [files] files in [folder] (as [folderOf] names it) may use [library]. */
    data class LibraryLimit(val library: String, val folder: String, val files: Int)

    class Allowed(val edges: Set<Edge>, val libraries: List<LibraryLimit>)

    /** `implementation(projects.core.model)`, `"implementation"(project(":core:model"))` and the like. */
    private val dependency = Regex(""""?(\w+)"?\(\s*(?:projects\.([\w.]+)|project\(\s*(?:path\s*=\s*)?"([\w:-]+)"\s*\))""")

    private val mention = Regex("""\bprojects\.\w|\bproject\(\s*(?:path\s*=\s*)?"""")

    fun edges(module: String, buildFile: String): List<Edge> = DesignGuard.codeLines(buildFile).flatMap { line ->
        dependency.findAll(line).map { m -> Edge(module, m.groupValues[1], m.groupValues[2].replace('.', ':') + m.groupValues[3].removePrefix(":")) }
    }

    /** Lines that name a module but give no [edges] for it. */
    fun unread(buildFile: String): List<String> = DesignGuard.codeLines(buildFile)
        .filter { line -> mention.findAll(line).count() != dependency.findAll(line).count() }.map { it.trim() }

    fun isNeverAllowed(edge: Edge): Boolean {
        val feature = edge.to.startsWith("feature:")
        return when {
            edge.from.startsWith("core:") -> feature || edge.to == "app"
            edge.from.startsWith("feature:") -> feature || edge.to == "app"
            else -> false
        }
    }

    /**
     * Lines of three words: `core:data api core:model` is an edge, `org.connectbot.sshlib core/remote *` a library's
     * users (a number of files, or `*` for its wrapper). `#` starts a comment.
     */
    fun parse(text: String): Allowed {
        val lines = text.lineSequence().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.map { line ->
            line.split(Regex("\\s+")).also { check(it.size == 3) { "not three words: $line" } }
        }.toList()
        val (libraries, edges) = lines.partition { '.' in it[0] }
        return Allowed(
            edges.map { (from, configuration, to) -> Edge(from, configuration, to) }.toSet(),
            libraries.map { (library, folder, files) -> LibraryLimit(library, folder, if (files == "*") Int.MAX_VALUE else files.toInt()) },
        )
    }

    /** (library, folder) → how many Kotlin files there name the library's package, in every module's code that ships. */
    fun libraryUsers(root: File, libraries: Set<String>): Map<Pair<String, String>, Int> =
        listOf("app", "core", "feature", "store").flatMap { File(root, it).walkTopDown().onEnter { dir -> dir.name != "build" }.toList() }
            .filter { it.extension == "kt" && !it.invariantSeparatorsPath.contains(Regex("/src/(test|androidTest)/")) }
            .flatMap { file ->
                val code = DesignGuard.codeLines(file.readText())
                libraries.filter { library -> code.any { "$library." in it } }.map { it to folderOf(file.parentFile.relativeTo(root).invariantSeparatorsPath) }
            }
            .groupingBy { it }.eachCount()

    /** `core/data/src/main/kotlin/dev/locus/core/data/mcp` → `core/data/mcp`: the module, then the package below its own. */
    fun folderOf(path: String): String {
        val module = path.substringBefore("/src/")
        val inside = path.substringAfter("/dev/locus/", "").removePrefix(module).trim('/')
        return if (inside.isEmpty()) module else "$module/$inside"
    }
}
