package dev.locus.core.designsystem

import java.io.File
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * In a test that uses MainDispatcherRule, every view model it builds is cleared before Main is reset
 * (docs/TESTING.md, "View models"; #800). A view model's work that ends on a real thread resumes on Main,
 * and if that happens while the rule resets Main a test fails at random. So each `FooViewModel(` the test
 * builds sits inside the arguments of `own(...)` (the rule's) or a ViewModelHost's `add(...)`. A subclass
 * of a test base class that has the rule counts as using it. Like the other repository guards here, it
 * reads every module's `src/test`.
 */
class OwnedViewModelsGuardTest {

    @Test
    fun everyViewModelATestBuildsIsOwned() {
        val root = findRoot()
        val test = "${File.separator}src${File.separator}test${File.separator}"
        val files = root.walkTopDown()
            .onEnter { it.name != "build" && !it.name.startsWith(".") }
            .filter { it.extension == "kt" && it.path.contains(test) }
            .associateWith { it.readText() }
        val bases = files.values.filter { it.contains(RULE) }.flatMap { BASE.findAll(it).map { m -> m.groupValues[1] } }.toSet()
        val offenders = files.filter { (_, text) -> usesRule(text, bases) }.flatMap { (file, text) ->
            unowned(text).map { line -> "${file.relativeTo(root)}:$line: ${text.lines()[line - 1].trim()}" }
        }
        assertTrue(
            offenders.isEmpty(),
            "Hand each view model a test builds to main.own(...) or a ViewModelHost's add(...), so it is cleared " +
                "before MainDispatcherRule resets Main:\n" + offenders.joinToString("\n") { "  $it" },
        )
    }

    @Test
    fun aViewModelInsideOwnOrAHostsAddIsOwned() {
        val source = """
            private val host = ViewModelHost()
            private fun vm(g: TestGraph) = main.own(TasksViewModel(g.tasks, FakeCalendarReader(), g.io))
            fun a() { val vm = host.add(
                WorkspaceViewModel(g.workspaceRepository, Other(g.io)) {},
            ) }
            fun b(other: ViewModelHost) = other.add(LinuxViewModel(g.linux) { closed++ })
            fun c() = own(object : LibraryViewModel(g.library) {})
        """.trimIndent()
        assertEquals(emptyList(), unowned(source))
    }

    @Test
    fun aViewModelOutsideThemIsNotOwned() {
        val source = """
            private val host = ViewModelHost()
            private fun vm(g: TestGraph) = TasksViewModel(g.tasks, FakeCalendarReader(), g.io)
            val list = mutableListOf<ViewModel>().apply { add(LibraryViewModel(g.library)) }
            val wrapped = host.add(Holder()).also { WorkspaceViewModel(g.io) }
            snap("x") { TasksRoute(viewModel = LinuxViewModel(g.linux) {}) }
            val named = dev.locus.feature.tasks.TasksViewModel(g.tasks)
            val vm = cached ?: LibraryViewModel(g.library)
        """.trimIndent()
        assertEquals(listOf(2, 3, 4, 5, 6, 7), unowned(source))
    }

    @Test
    fun declarationsCommentsAndStringsAreNotBuilds() {
        val source = """
            /** Unlike TasksViewModel(...), this one is owned. */
            private class FakeTasksViewModel(x: Int) : TasksViewModel(x) // TasksViewModel(
            val name = "LibraryViewModel(" + ${"\"\"\""}WorkspaceViewModel(${"\"\"\""}
            fun ViewModel.unrelated() = Unit
        """.trimIndent()
        assertEquals(emptyList(), unowned(source))
    }

    @Test
    fun aSubclassOfARuleBaseUsesTheRule() {
        val bases = BASE.findAll("abstract class ImportChatsTestBase {\n  val main = MainDispatcherRule()").map { it.groupValues[1] }.toSet()
        assertTrue(usesRule("class ImportChatsFailuresTest : ImportChatsTestBase() {", bases))
        assertTrue(!usesRule("class PlainTest {", bases))
    }

    private fun findRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        return dir ?: error("no settings.gradle.kts above ${File("").absolutePath}")
    }

    private companion object {
        const val RULE = "MainDispatcherRule"

        /** Test base classes a file declares; their subclasses get the rule without naming it. */
        val BASE = Regex("""\b(?:abstract|open)\s+class\s+(\w+)""")

        /** Strings, chars, `quoted names` and comments, blanked (newlines kept) so their brackets and names don't count. */
        val NOT_CODE = Regex(
            listOf(
                """"{3}[\s\S]*?"{3}""",
                """"(?:\\.|[^"\\\n])*"""",
                """'(?:\\.|[^'\\])'""",
                """`[^`\n]*`""",
                """//[^\n]*""",
                """/\*[\s\S]*?\*/""",
            ).joinToString("|"),
        )

        /** What comes just before an opening bracket: an optional receiver and the name called. */
        val CALLEE = Regex("""(?:(\w+)\s*\.\s*)?(\w+)\s*(?:<[^<>()]*>)?\s*$""")

        val VIEW_MODEL = Regex("""[A-Z]\w*ViewModel""")

        /** Names a ViewModelHost goes by in a file: `val host = ViewModelHost()` or `host: ViewModelHost`. */
        val HOST = Regex("""\b(\w+)\s*(?::\s*ViewModelHost\b|=\s*ViewModelHost\s*\()""")

        fun usesRule(text: String, bases: Set<String>): Boolean =
            text.contains(RULE) || bases.any { Regex(""":\s*$it\s*\(""").containsMatchIn(text) }

        /**
         * The lines of [source] that build a view model outside the arguments of `own(...)` or a host's
         * `add(...)`. A `FooViewModel(` after `class` or `fun` declares one, and after `:` (but not
         * `object :`) calls a superclass constructor; neither builds one.
         */
        fun unowned(source: String): List<Int> {
            val code = NOT_CODE.replace(source) { m -> if (m.value.startsWith("\"")) "\"\"" + "\n".repeat(m.value.count { it == '\n' }) else m.value.replace(Regex("[^\\n]"), " ") }
            val hosts = HOST.findAll(code).map { it.groupValues[1] }.toSet()
            val owning = ArrayDeque<Boolean>()
            val lines = mutableListOf<Int>()
            code.forEachIndexed { i, c ->
                when (c) {
                    '(' -> {
                        val before = code.substring(maxOf(0, i - LOOK_BACK), i)
                        val callee = CALLEE.find(before)
                        val receiver = callee?.groupValues?.get(1).orEmpty()
                        val name = callee?.groupValues?.get(2).orEmpty()
                        val start = callee?.range?.first ?: before.length
                        val prefix = before.substring(0, start).trimEnd()
                        val built = VIEW_MODEL.matches(name) && !declares(prefix)
                        if (built && owning.none { it }) lines += code.substring(0, i).count { it == '\n' } + 1
                        owning.addLast(name == "own" || (name == "add" && receiver in hosts))
                    }
                    ')' -> owning.removeLastOrNull()
                }
            }
            return lines.distinct()
        }

        private fun declares(prefix: String): Boolean =
            Regex("""\b(?:class|fun)$""").containsMatchIn(prefix) ||
                (prefix.endsWith(":") && !prefix.endsWith("?:") && !Regex("""\bobject\s*:$""").containsMatchIn(prefix))

        const val LOOK_BACK = 200
    }
}
