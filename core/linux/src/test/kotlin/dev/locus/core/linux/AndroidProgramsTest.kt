package dev.locus.core.linux

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Only the few files a program built for Android needs are bound, from where each Android version has them, and only when asked for. */
class AndroidProgramsTest {
    private val apex = "/apex/com.android.runtime"
    private val system = listOf("libc", "libm", "libdl", "liblog", "libc++", "libz", "libandroid", "libbinder").map { "/system/lib64/$it.so" } +
        listOf("/system/bin/linker64", "/system/bin/sh", "/system/bin/am", "/system/bin/pm", "/system", "/system/bin", "/system/lib64")
    private val modern = system + listOf("libc", "libm", "libdl", "libdl_android").map { "$apex/lib64/bionic/$it.so" } +
        listOf("$apex/bin/linker64", "/apex", apex, "/linkerconfig", "/linkerconfig/ld.config.txt")

    @Test
    fun `since Android 10 the linker and C library come from the runtime APEX`() {
        assertEquals(
            listOf(
                "$apex/bin/linker64:/system/bin/linker64",
                "$apex/bin/linker64:$apex/bin/linker64",
                "$apex/lib64/bionic/libc.so:/system/lib64/libc.so",
                "$apex/lib64/bionic/libm.so:/system/lib64/libm.so",
                "$apex/lib64/bionic/libdl.so:/system/lib64/libdl.so",
                "$apex/lib64/bionic/libdl_android.so:/system/lib64/libdl_android.so",
                "/system/lib64/liblog.so:/system/lib64/liblog.so",
                "/system/lib64/libc++.so:/system/lib64/libc++.so",
            ),
            AndroidPrograms.binds { it in modern },
        )
    }

    @Test
    fun `before Android 10 they come from system, and nothing missing is named`() {
        assertEquals(
            listOf("/system/bin/linker64").map { "$it:$it" } + listOf("libc", "libm", "libdl", "liblog", "libc++").map { "/system/lib64/$it.so:/system/lib64/$it.so" },
            AndroidPrograms.binds { it in system },
        )
    }

    @Test
    fun `without a file it can't start without, nothing is bound`() {
        listOf("libc", "libm", "libdl", "liblog").forEach { lib -> assertEquals(emptyList(), AndroidPrograms.binds { it in system && it != "/system/lib64/$lib.so" }, lib) }
        assertEquals(emptyList(), AndroidPrograms.binds { it in system && it != "/system/bin/linker64" })
        assertEquals(emptyList(), AndroidPrograms.binds { false })
    }

    @Test
    fun `proot gets the files and keeps every other option, and gets none unless asked`() {
        val paths = ProotArgs.Paths("/proot", "/rootfs", "/tmp-host", "/ws", "/fakes", "/shadow")
        fun args(files: List<String>) = GuestLaunch(paths, listOf("stat"), setOf(7), listOf("/dev/binder"), files).proot("/workspace")
        val files = AndroidPrograms.binds { it in modern }
        val plain = GuestLaunch(paths, listOf("stat"), setOf(7), listOf("/dev/binder")).proot("/workspace")
        assertTrue(plain.none { "/system" in it || "/apex" in it })
        assertEquals(plain, args(emptyList()))
        val with = args(files)
        assertEquals(files, with.filter { "/system" in it || "/apex" in it })
        assertEquals(plain, with.toMutableList().apply { val at = indexOf(files.first()) - 1; repeat(files.size * 2) { removeAt(at) } })
        assertTrue("/shadow:/dev/binder" in with)
    }

    @Test
    fun `a launch asks through its coroutine, on any thread, and nothing after it does`() = runBlocking {
        assertFalse(AndroidPrograms.wanted())
        withContext(AndroidPrograms.element(true)) { withContext(Dispatchers.IO) { assertTrue(AndroidPrograms.wanted()) } }
        withContext(AndroidPrograms.element(false)) { assertFalse(AndroidPrograms.wanted()) }
        withContext(Dispatchers.IO) { assertFalse(AndroidPrograms.wanted()) }
    }
}
