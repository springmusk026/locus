package dev.locus.core.model

import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.Timeout

/** File globs of project rules and `.locusignore`. */
class PathGlobTest {
    @get:Rule
    val timeout: Timeout = Timeout(20, TimeUnit.SECONDS)

    private fun hits(glob: String, vararg texts: String) = texts.forEach { assertTrue(PathGlob(glob).matches(it), "$glob should match $it") }
    private fun misses(glob: String, vararg texts: String) = texts.forEach { assertFalse(PathGlob(glob).matches(it), "$glob shouldn't match $it") }

    @Test
    fun `stars, question marks and folders`() {
        hits("*.log", ".log", "a.log", "a.b.log")
        misses("*.log", "a.logs", "x/a.log", "")
        hits("src/**/*.ts", "src/a.ts", "src/x/y/a.ts")
        misses("src/**/*.ts", "src", "lib/src/a.ts", "srcx/a.ts")
        hits("**/build", "build", "a/build", "a/b/build")
        misses("**/build", "abuild", "a/build/x")
        hits("data/**", "data/", "data/a", "data/a/b")
        misses("data/**", "data")
        hits("a?c", "abc", "a😀c")
        misses("a?c", "ac", "a/c", "abbc")
        hits("", "")
        misses("", "a")
        // Regex characters are literal.
        hits("a.c+(x)[1]{2}\\d$", "a.c+(x)[1]{2}\\d$")
        misses("a.c", "abc")
    }

    @Test
    fun `any number of stars is quick`() {
        val name = "a".repeat(250) + "c"
        for (stars in listOf(6, 40, 400)) {
            misses("*a".repeat(stars) + "b", name)
            misses("**a".repeat(stars) + "b", name)
            misses("**/a".repeat(stars) + "b", "a/".repeat(500) + "c")
        }
        hits("*a".repeat(100) + "c", name)
        // A run of them says no more than one.
        hits("*".repeat(200_000), "a/b")
        misses("**/".repeat(100_000) + "b", name)
    }

    @Test
    fun `says the same as the regular expression it replaced`() {
        val random = Random(20261229)
        fun draw(from: String, most: Int) = buildString { repeat(random.nextInt(most + 1)) { append(from[random.nextInt(from.length)]) } }
        var matched = 0
        repeat(60_000) {
            val glob = draw("ab/*?*.", 7)
            val text = draw("ab/.", 8)
            val expected = regex(glob).matches(text)
            if (expected) matched++
            assertEquals(expected, PathGlob(glob).matches(text), "'$glob' on '$text'")
        }
        assertTrue(matched > 1_000, "only $matched pairs matched")
    }

    /** What project rules matched with before. */
    private fun regex(glob: String): Regex {
        val out = StringBuilder()
        var i = 0
        while (i < glob.length) {
            when {
                glob.startsWith("**/", i) -> { out.append("(?:.*/)?"); i += 3 }
                glob.startsWith("**", i) -> { out.append(".*"); i += 2 }
                else -> { out.append(when (glob[i]) { '*' -> "[^/]*"; '?' -> "[^/]"; else -> Regex.escape(glob[i].toString()) }); i++ }
            }
        }
        return Regex(out.toString())
    }
}
