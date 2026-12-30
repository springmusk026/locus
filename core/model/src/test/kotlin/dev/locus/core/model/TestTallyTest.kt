package dev.locus.core.model

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** How many tests a run says passed or failed when its output holds one tally, several, or only a part of them. */
class TestTallyTest {
    private fun run(command: String, output: String, exit: Int = 0) =
        Verification.ofRunCommand("""{"command":${JsonPrimitive(command)}}""", "Exit code $exit (2.0 s).\n$output", isError = exit != 0)!!

    private fun cargo(passed: Int, failed: Int = 0, took: String = "0.0${passed}s") =
        "test result: ${if (failed == 0) "ok" else "FAILED"}. $passed passed; $failed failed; 0 ignored; 0 measured; 0 filtered out; finished in $took"

    @Test
    fun `cargo's unit and doc tests are added up`() {
        val o = run("cargo test", listOf(cargo(44), cargo(3), cargo(0)).joinToString("\n"))
        assertEquals(47, o.tests)
        assertEquals("47 passed", o.summary)
        assertEquals(44, run("cargo test", listOf(cargo(44), cargo(0)).joinToString("\n")).tests)
    }

    @Test
    fun `a failure in one workspace counts, whatever the last one says`() {
        val both = "Tests:       2 failed, 40 passed, 42 total\n> web\nTests:       5 passed, 5 total"
        val failed = run("npm test --workspaces", both, exit = 1)
        assertEquals(2, failed.tests)
        assertEquals("2 failed, 45 passed", failed.summary)
        val hidden = run("npm test --workspaces", both)
        assertEquals(Verification.Verdict.UNCERTAIN, hidden.verdict)
        assertNull(hidden.tests)
    }

    @Test
    fun `tallies that may count the same tests twice give no number`() {
        val same = "Tests:       5 passed, 5 total"
        assertNull(run("npm test", "$same\n$same").tests)
        assertNull(run("npm test && npm run test:e2e", "Tests:       5 passed, 5 total\nTests:       9 passed, 9 total").tests)
        assertEquals(Verification.Verdict.PASSED, run("npm test", "$same\n$same").verdict)
        assertNull(run("npm test", "$same\n$same").summary)
        // A failure among them still counts.
        val bad = "Tests:       1 failed, 4 passed, 5 total"
        assertEquals(Verification.Verdict.UNCERTAIN, run("npm test", "$bad\n$bad").verdict)
    }

    @Test
    fun `output that was cut gives a number only from a runner that ends with its total`() {
        val note = "[… 12,000 characters cut from the middle. The whole output is in tool-output/x.txt]"
        assertEquals(12, run("pytest", "$note\n===== 12 passed in 0.52s =====").tests)
        assertNull(run("cargo test", "$note\n${cargo(12)}").tests)
        assertNull(run("pytest", "== 3 passed in 0.1s ==\n$note\n===== 12 passed in 0.52s =====").tests)
    }

    @Test
    fun `each runner's own words`() {
        assertEquals(44, run("mvn test", "[INFO] Tests run: 46, Failures: 0, Errors: 0, Skipped: 2").tests)
        assertEquals(3, run("mvn test", "[ERROR] Tests run: 46, Failures: 1, Errors: 2, Skipped: 0", exit = 1).tests)
        assertEquals(44, run("dotnet test", "Passed!  - Failed:     0, Passed:    44, Skipped:     0, Total:    44, Duration: 2 s").tests)
        assertEquals(9, run("python -m unittest", "Ran 9 tests in 0.004s\n\nOK").tests)
        assertNull(run("python -m unittest", "Ran 9 tests in 0.004s\n\nOK (skipped=2)").tests)
        assertEquals(2, run("python -m unittest", "Ran 9 tests in 0.004s\n\nFAILED (failures=1, errors=1)", exit = 1).tests)
        assertEquals(1, run("./gradlew test", "12 tests completed, 1 failed", exit = 1).tests)
        assertNull(run("./gradlew test", "BUILD SUCCESSFUL in 2s").tests)
    }

    @Test
    fun `a command over SSH is read like one on the phone, with the machine it ran on`() {
        val o = Verification.ofRunCommand("""{"host":"build-server","command":"npm test"}""", "Exit code 1.\nTests:       2 failed, 42 passed, 44 total", isError = true)!!
        assertEquals("build-server", o.host)
        assertEquals(2, o.tests)
        assertEquals(Verification.Verdict.FAILED, Verification.ofRunCommand("""{"command":"npm test"}""", "Killed by signal KILL.\n", isError = true)?.verdict)
        assertNull(Verification.ofRunCommand("""{"command":"npm test"}""", "Can't reach build-server.", isError = true))
    }
}
