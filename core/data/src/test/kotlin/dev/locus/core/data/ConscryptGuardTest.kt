package dev.locus.core.data

import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every Robolectric class here switches Conscrypt off. One that doesn't leaves Conscrypt as the first security provider
 * for the tests after it in the same JVM, and the SSH tests' key exchange then fails, depending on the order.
 */
class ConscryptGuardTest {
    @Test
    fun `every Robolectric test class has ConscryptMode OFF`() {
        val classes = File("src/test").walk().filter { it.extension == "kt" }.map { it to it.readLines() }
            .filter { (_, lines) -> lines.any(RUNNER::containsMatchIn) }.toList()
        assertTrue(classes.size > 20, "reads this module's tests: ${classes.size}")
        val without = classes.filter { (_, lines) -> lines.count(RUNNER::containsMatchIn) > lines.count { it.startsWith(OFF) } }
        assertEquals(emptyList(), without.map { (file, _) -> file.name }, "add $OFF")
    }

    private companion object {
        val RUNNER = Regex("""^@RunWith\((?:Parameterized)?RobolectricTestRunner::class\)""")
        const val OFF = "@ConscryptMode(ConscryptMode.Mode.OFF)"
    }
}
