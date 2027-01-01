package dev.locus.core.designsystem

/**
 * Finds the sheets in [files] (path to text) that go away in one frame with the code around them: under an `if`, a
 * `?.let` or an `else` without a sheet on the other side, or after an early return. A function that only picks which
 * sheet to show is fine as long as every caller shows it under a host.
 */
internal class SheetGuard(files: Map<String, String>) {

    private class Source(val code: String) {
        val hosted: List<IntRange> = HOST.findAll(code).map { it.range.first..code.closing(code.closing(it.range.last) + 2) }.toList()
        val functions: List<Function> = FUNCTION.findAll(code).mapNotNull { m ->
            val body = BODY.matchAt(code, code.closing(m.range.last) + 1)?.range?.last ?: return@mapNotNull null
            Function(m.groupValues[2], body..code.closing(body), preview = "Preview" in m.groupValues[1])
        }.toList()

        /** The function around [at], or all of the text (the guard's own tests). */
        fun around(at: Int) = functions.lastOrNull { at in it.body } ?: Function("", -1..code.length, preview = false)
    }

    private class Function(val name: String, val body: IntRange, val preview: Boolean)

    private val sources = files.mapValues { (_, text) -> Source(DesignGuard.codeLines(text).joinToString("\n") { it.replace(STRING, "\"\"").replace(COMMENT, "") }) }

    /** What is named like a sheet but is data ("UpdateSheet(update = true)"). */
    private val data = sources.values.flatMap { source -> CLASS.findAll(source.code).map { it.groupValues[1] } }.toSet()

    /** Each found sheet as "path: name". */
    fun bare(): List<String> = sources.flatMap { (path, source) ->
        SHEET.findAll(source.code)
            .filter { it.groupValues[1] !in data }
            .filter { call -> source.hosted.none { call.range.first in it } }
            .filter { call -> source.around(call.range.first).let { f -> drops(source.code, f.body.first + 1, call.range.first) && !onlyHosted(f.name) } }
            .map { "$path: ${it.groupValues[1]}" }
    }

    /** Whether something between [start] and the sheet at [at] takes it away without another in its place. */
    private fun drops(code: String, start: Int, at: Int): Boolean {
        val line = code.substring(code.lastIndexOf('\n', at) + 1, at)
        return LINE_IF.containsMatchIn(line) || RETURN.containsMatchIn(code.substring(start, at)) || code.blocksAround(start, at).any { dropsBlock(code, it) }
    }

    private fun dropsBlock(code: String, open: Int): Boolean {
        val head = code.substring(code.lastIndexOf('\n', open) + 1, open).trimEnd()
        val end = code.closing(open)
        return when {
            "->" in head -> false
            head.endsWith("?.let") -> true
            head.endsWith("else") -> !SHEET.containsMatchIn(code.substring(code.opening(code.lastIndexOf('}', open)), open))
            BLOCK_IF.containsMatchIn(head) -> !code.substring(end + 1).trimStart().startsWith("else") && "return" !in code.substring(open, end)
            else -> false
        }
    }

    /** Whether function [name] is called, and only under hosts, by functions of which that is true, or in previews. */
    private fun onlyHosted(name: String, seen: Set<String> = emptySet()): Boolean {
        if (name.isEmpty()) return false
        val call = Regex("""(?<!fun )(?<!super\.)\b$name\(""")
        val calls = sources.values.filter { "$name(" in it.code }.flatMap { source -> call.findAll(source.code).map { source to it.range.first } }
        return calls.isNotEmpty() && calls.all { (source, at) ->
            val caller = source.around(at)
            source.hosted.any { at in it } || caller.preview || caller.name !in seen + name && onlyHosted(caller.name, seen + name)
        }
    }

    private companion object {
        val HOST = Regex("""\bSheet(?:For|When|Pages)\(""")
        val SHEET = Regex("""(?<!fun )(?<!class )\b([A-Z]\w*Sheet)\(""")
        val CLASS = Regex("""\bclass (\w+Sheet)\b""")
        val FUNCTION = Regex("""((?:@Preview[^\n]*\n\s*(?:@[^\n]*\n\s*)*)?)[^\n]*\bfun (?:[\w.<>]+\.)?(\w+)\(""")
        /** A function's own braces, not those in an expression body. */
        val BODY = Regex("""\s*(?::[^\n={]*)?\{""")
        val RETURN = Regex("""(?:\?: |\bif \([^\n]*\) )return\b(?!@)""")
        val LINE_IF = Regex("""^\s*if \(.*\) (?:[a-z]\w*\.)*$""")
        val BLOCK_IF = Regex("""\bif \(.*\)$""")
        val STRING = Regex(""""(?:[^"\\]|\\.)*"""")
        val COMMENT = Regex("""(^|\s)//.*""")

        fun String.closing(open: Int): Int {
            var depth = 0
            for (i in open until length) {
                if (this[i] in "({") depth++
                if (this[i] in ")}" && --depth == 0) return i
            }
            return lastIndex
        }

        fun String.opening(close: Int): Int {
            var depth = 0
            for (i in close downTo 0) {
                if (this[i] in ")}") depth++
                if (this[i] in "({" && --depth == 0) return i
            }
            return 0
        }

        /** Where the braces open that are still open at [at]. */
        fun String.blocksAround(start: Int, at: Int): List<Int> {
            val open = ArrayDeque<Int>()
            for (i in start until at) {
                if (this[i] == '{') open.addLast(i)
                if (this[i] == '}') open.removeLastOrNull()
            }
            return open
        }
    }
}
