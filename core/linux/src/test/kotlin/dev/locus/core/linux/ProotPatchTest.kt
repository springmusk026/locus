package dev.locus.core.linux

import org.junit.Test
import java.io.File
import kotlin.test.assertTrue

/**
 * proot makes itself non-dumpable at startup and its tracees dumpable again
 * (`tools/proot-patches/0001-tracer-not-dumpable.patch`, docs/design/linux-isolation.md, layer 1).
 */
class ProotPatchTest {
    private val root: File = run {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        dir ?: error("no settings.gradle.kts above ${File("").absolutePath}")
    }
    private val patch = File(root, "tools/proot-patches/0001-tracer-not-dumpable.patch")

    /** Lines of the patch's section for [path] (from its `diff --git` line to the next one). */
    private fun section(path: String): List<String> {
        val lines = patch.readLines()
        val start = lines.indexOfFirst { it == "diff --git a/$path b/$path" }
        assertTrue(start >= 0, "the patch changes $path")
        val end = lines.drop(start + 1).indexOfFirst { it.startsWith("diff --git ") }.let { if (it < 0) lines.size else start + 1 + it }
        return lines.subList(start, end)
    }

    @Test
    fun `the build applies every proot patch`() {
        val script = File(root, "tools/build-proot.sh").readText()
        val buildProot = script.substringAfter("build_proot() {").substringBefore("\n}\n")
        assertTrue("tools/proot-patches/*.patch" in buildProot, "build_proot loops over tools/proot-patches/*.patch")
        assertTrue("git -C \"\$dir\" apply --whitespace=nowarn \"\$p\"" in buildProot, "build_proot applies each patch with git apply")
    }

    @Test
    fun `the tracer is made non-dumpable in main`() {
        val added = section("src/cli/cli.c").filter { it.startsWith("+") && !it.startsWith("+++") }
        assertTrue(added.any { "prctl(PR_SET_DUMPABLE, 0" in it }, "cli.c adds prctl(PR_SET_DUMPABLE, 0, ...)")
        assertTrue(added.any { MARKER in it }, "cli.c fails with the marker message")
    }

    @Test
    fun `the tracee is made dumpable before PTRACE_TRACEME`() {
        val lines = section("src/tracee/event.c")
        val dumpable = lines.indexOfFirst { it.startsWith("+") && "prctl(PR_SET_DUMPABLE, 1" in it }
        val traceMe = lines.indexOfFirst { "PTRACE_TRACEME" in it && !it.startsWith("-") }
        assertTrue(dumpable >= 0, "event.c adds prctl(PR_SET_DUMPABLE, 1, ...)")
        assertTrue(traceMe >= 0, "the event.c hunk shows ptrace(PTRACE_TRACEME, ...)")
        assertTrue(dumpable < traceMe, "prctl(PR_SET_DUMPABLE, 1) comes before PTRACE_TRACEME")
        assertTrue(lines.any { it.startsWith("+") && "\"$TRACEE_MARKER\"" in it }, "event.c reports a failure as \"$TRACEE_MARKER\"")
    }

    @Test
    fun `the committed proot binaries are built with the patch`() {
        for (abi in listOf("arm64-v8a", "x86_64")) {
            val so = File(root, "core/linux/src/main/jniLibs/$abi/libproot.so")
            assertTrue(so.isFile, "$so exists")
            val bytes = String(so.readBytes(), Charsets.ISO_8859_1)
            assertTrue(MARKER in bytes, "$abi/libproot.so contains \"$MARKER\"; rebuild it with tools/build-proot.sh")
            assertTrue(TRACEE_MARKER in bytes, "$abi/libproot.so contains \"$TRACEE_MARKER\" (the event.c hunk); rebuild it with tools/build-proot.sh")
        }
    }

    private companion object {
        const val MARKER = "proot: can't make the tracer non-dumpable"

        /** The event.c hunk's `note(tracee, ERROR, SYSTEM, ...)` text; upstream proot has no such string. */
        const val TRACEE_MARKER = "prctl(PR_SET_DUMPABLE)"
    }
}
