package dev.locus.core.linux

import java.io.File
import kotlinx.coroutines.asContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Programs built for Android itself (Bionic) in Locus's Linux, such as Google's Antigravity CLI
 * (docs/design/linux-isolation.md, "Programs built for Android"). They need Android's own linker and C
 * library, which Alpine doesn't have, so a launch that asks for them ([element]) gets those few files of the
 * phone bound, and nothing else of `/system` or `/apex`: the rest holds Android's own tools (`am`, `pm`,
 * `content`, `cmd`), which would run as Locus. Launches that don't ask are as they were.
 *
 * A thread-local carried by the coroutine, as ChatScope is, so what starts an agent needn't pass it down.
 */
object AndroidPrograms {
    private val local = ThreadLocal<Boolean?>()

    /** Set for the coroutine: the Linux programs it starts can be ones built for Android. Empty when [on] is false. */
    fun element(on: Boolean): CoroutineContext = if (on) local.asContextElement(true) else EmptyCoroutineContext

    /** Whether the launch running on this thread asked for them. */
    internal fun wanted(): Boolean = local.get() == true

    /**
     * A file in Linux's home that says a program built for Android is installed there; its installer makes it. The user's
     * own terminal then gets the files too, so the program can be run by hand (its sign-in, its usage).
     */
    const val MARK = ".locus-agents/android-programs"

    /**
     * proot's `-b` values (`host:guest`) for the files, each from where this phone has it ([exists]): since Android 10 the
     * linker and the C library are in the runtime APEX, before that in `/system` itself. Only files that exist are named,
     * since binding a missing one makes proot invent it. Empty when a file such a program can't start without is missing.
     */
    fun binds(exists: (String) -> Boolean = { File(it).exists() }): List<String> {
        fun source(inApex: String, inSystem: String) = listOf("$APEX/$inApex", inSystem).firstOrNull(exists)
        val linker = source("bin/linker64", LINKER)
        val core = (NEEDED + OPTIONAL).associateWith { source("lib64/bionic/$it", "$LIBS/$it") }
        val log = "$LIBS/$LIBLOG".takeIf(exists)
        if (linker == null || log == null || NEEDED.any { core[it] == null }) return emptyList()
        return buildList {
            add("$linker:$LINKER")
            if (linker != LINKER) add("$linker:$linker")
            core.forEach { (name, host) -> if (host != null) add("$host:$LIBS/$name") }
            add("$log:$log")
            // liblog's own C++ library.
            "$LIBS/libc++.so".takeIf(exists)?.let { add("$it:$it") }
        }
    }

    private const val APEX = "/apex/com.android.runtime"
    private const val LINKER = "/system/bin/linker64"
    private const val LIBS = "/system/lib64"
    private const val LIBLOG = "liblog.so"
    private val NEEDED = listOf("libc.so", "libm.so", "libdl.so")

    /** Not on Android 8. */
    private val OPTIONAL = listOf("libdl_android.so")
}
