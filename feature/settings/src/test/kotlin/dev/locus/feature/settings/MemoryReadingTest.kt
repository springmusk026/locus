package dev.locus.feature.settings

import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Settings → Diagnostics → Memory (#658): /proc/self/status read, and the row's lines in each state. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MemoryReadingTest {
    private val res: Resources get() = ApplicationProvider.getApplicationContext<Context>().resources
    private val mib = 1024L * 1024
    private val gib = 1024 * mib

    private val status = """
        Name:	dev.locus
        Umask:	0077
        State:	S (sleeping)
        VmPeak:	47817100 kB
        VmRSS:	  402116 kB
        RssAnon:	  301204 kB
        RssFile:	   98560 kB
        RssShmem:	    2352 kB
        VmSwap:	  120668 kB
        Threads:	112
    """.trimIndent()

    @Test fun `anonymous memory is RssAnon plus VmSwap`() {
        assertEquals((301_204L + 120_668L) * 1024, MemoryReading.anonymousFromStatus(status))
        assertEquals(0L, MemoryReading.anonymousFromStatus("RssAnon:\t0 kB\nVmSwap:\t0 kB\n"))
    }

    @Test fun `either field missing or garbled is unreadable`() {
        assertNull(MemoryReading.anonymousFromStatus(status.lines().filterNot { it.startsWith("VmSwap") }.joinToString("\n")))
        assertNull(MemoryReading.anonymousFromStatus(status.lines().filterNot { it.startsWith("RssAnon") }.joinToString("\n")))
        assertNull(MemoryReading.anonymousFromStatus(status.replace("120668 kB", "lots")))
        assertNull(MemoryReading.anonymousFromStatus(""))
    }

    @Test fun `the row reads first, then the figure and the phone's limits`() {
        assertEquals(listOf("Reading…"), memoryLines(res, null))
        assertEquals(
            listOf("412 MB now", "Play's limits here: 3.25 GB in front, 1.75 GB in the background"),
            memoryLines(res, MemoryReading(412 * mib + 5, (11.2 * gib).toLong())),
        )
        assertEquals(
            listOf("412 MB now", "Play sets no limit for this phone's memory size"),
            memoryLines(res, MemoryReading(412 * mib, 24 * gib)),
        )
        assertEquals(listOf("Couldn't read", "Play's limits here: 2.25 GB in front, 1.5 GB in the background"), memoryLines(res, MemoryReading(null, (7.4 * gib).toLong())))
        assertEquals(listOf("412 MB now"), memoryLines(res, MemoryReading(412 * mib, 0)), "no limits line while the phone's memory is unknown")
    }
}
