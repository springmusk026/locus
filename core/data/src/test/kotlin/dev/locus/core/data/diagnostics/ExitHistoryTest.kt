package dev.locus.core.data.diagnostics

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.ContextWrapper
import dev.locus.core.datastore.DiagnosticsLog
import dev.locus.core.datastore.SecretStore
import dev.locus.core.testing.InMemoryDataStore
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.ConscryptMode
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [DiagnosticsRepository.recordExitsSinceLastStart] over Android's exit history: what it logs, scrubbed and cut to size,
 * and the mark that keeps the next start from logging the same exits again (docs/design/diagnostics.md).
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class ExitHistoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private val context: Application = RuntimeEnvironment.getApplication()
    private val fakeKey = "sk-proj-abcdefghijklmnopqrstuvwx"
    private val log by lazy { DiagnosticsLog(File(tmp.root, "diagnostics")) }
    private val markFile by lazy { File(tmp.root, "diagnostics/exits-checked.mark") }

    private fun repository(ctx: Context = context) = DiagnosticsRepository(ctx, log, SecretStore(InMemoryDataStore(emptyMap<String, String>())))

    private fun exit(at: Long, reason: Int, description: String, trace: String? = null) {
        val builder = ApplicationExitInfoBuilder.newBuilder()
            .setTimestamp(at).setReason(reason).setDescription(description)
            .setImportance(ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
            .setProcessName(context.packageName)
        trace?.let { builder.setTraceInputStream(it.byteInputStream()) }
        Shadows.shadowOf(context.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(builder.build())
    }

    @Test
    fun `exits are logged scrubbed, once, and a later start logs only newer ones`() {
        exit(1_000, ApplicationExitInfo.REASON_CRASH_NATIVE, "signal 11 with key $fakeKey")
        exit(2_000, ApplicationExitInfo.REASON_USER_REQUESTED, "swiped away")

        repository().recordExitsSinceLastStart()
        val first = log.entries()
        assertEquals(1, first.size, first.toString())
        assertEquals(DiagnosticsLog.Kind.EXIT, first.single().kind)
        assertTrue("signal 11" in first.single().text)
        assertFalse(fakeKey in first.single().text, first.single().text)
        // The mark is the newest exit seen, shown or not.
        assertEquals(2_000L, log.readMark("exits-checked"))

        repository().recordExitsSinceLastStart()
        assertEquals(1, log.entries().size, "the same exits aren't logged again")

        exit(3_000, ApplicationExitInfo.REASON_LOW_MEMORY, "lmkd")
        repository().recordExitsSinceLastStart()
        assertEquals(2, log.entries().size)
        assertEquals(3_000L, log.readMark("exits-checked"))
    }

    @Test
    fun `an ANR's trace is read, scrubbed, and cut to its first 24 KB`() {
        val trace = "\"main\" prio=5 tid=1 Blocked token=$fakeKey\n" + "y".repeat(40_000) + "TAIL"
        exit(5_000, ApplicationExitInfo.REASON_ANR, "Input dispatching timed out", trace)

        repository().recordExitsSinceLastStart()

        val text = log.entries().single().text
        assertTrue("\"main\" prio=5 tid=1 Blocked" in text, text.take(300))
        assertFalse(fakeKey in text)
        assertFalse("TAIL" in text, "only the start of the trace is kept")
        assertTrue(text.count { it == 'y' } < 24_000)
    }

    @Test
    fun `a failed read of the exit history logs nothing and leaves the mark`() {
        exit(1_000, ApplicationExitInfo.REASON_CRASH_NATIVE, "signal 11")
        val noActivityManager = object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any? = if (name == Context.ACTIVITY_SERVICE) null else super.getSystemService(name)
        }

        repository(noActivityManager).recordExitsSinceLastStart()

        assertTrue(log.entries().isEmpty())
        assertNull(log.readMark("exits-checked"))
        assertFalse(markFile.exists())
    }
}

/** Before Android 11 there is no exit history to read: nothing is logged or marked. */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [29], application = Application::class)
class ExitHistoryBeforeApi30Test {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `below API 30 the activity manager isn't asked and nothing is logged or marked`() {
        val log = DiagnosticsLog(File(tmp.root, "diagnostics"))
        val asked = mutableListOf<String>()
        val watching = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getSystemService(name: String): Any? = super.getSystemService(name).also { asked += name }
        }
        DiagnosticsRepository(watching, log, SecretStore(InMemoryDataStore(emptyMap<String, String>())))
            .recordExitsSinceLastStart()
        assertFalse(Context.ACTIVITY_SERVICE in asked, asked.toString())
        assertTrue(log.entries().isEmpty())
        assertNull(log.readMark("exits-checked"))
    }
}
