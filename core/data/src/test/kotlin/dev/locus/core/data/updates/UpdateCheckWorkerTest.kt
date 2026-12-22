package dev.locus.core.data.updates

import android.app.Application
import androidx.work.ListenableWorker.Result
import dev.locus.core.data.R
import dev.locus.core.data.tasks.postedTexts
import dev.locus.core.data.tasks.testWorker
import dev.locus.core.testing.FakeUpdatePlatform
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The daily update check's doWork over a scripted GitHub, with Android's own notification: it always succeeds, and
 * posts once for a new version, never for one that's up to date, skipped or already told, nor when the check fails.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class UpdateCheckWorkerTest {
    private val context = RuntimeEnvironment.getApplication()
    private val fixture = javaClass.getResource("/updates/latest-release.json")!!.readText()

    /** The test graph's fake platform, except that the notification is the real one. */
    private fun platform(fake: FakeUpdatePlatform): UpdatePlatform {
        val android = AndroidUpdatePlatform(context)
        return object : UpdatePlatform by fake {
            override fun notifyAvailable(version: String) = android.notifyAvailable(version)
            override fun clearNotification() = android.clearNotification()
        }
    }

    private class Check(val graph: TestGraph, val updates: Updates)

    /** A release build of 0.1.4 with the daily check turned on (unless [on] is false), GitHub answering with [latest]. */
    private suspend fun TestScope.check(on: Boolean = true, latest: String = fixture): Check {
        val g = TestGraph(backgroundScope, dispatcher = UnconfinedTestDispatcher(testScheduler))
        g.http = { req ->
            if (req.headers[HttpHeaders.IfNoneMatch] == "\"e1\"") {
                respond("", HttpStatusCode.NotModified)
            } else {
                respond(latest, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "\"e1\""))
            }
        }
        val updates = Updates(
            g.settingsRepository, ReleaseSource(g.httpClient), g.updateCache, g.updateWork, platform(g.updatePlatform),
            FakeUpdatePlatform.RELEASE_BUILD, backgroundScope, g.io, "dev.locus",
        )
        if (on) updates.setEnabled(true)
        return Check(g, updates)
    }

    private suspend fun Check.work(): Result = testWorker(context) { c, p -> UpdateCheckWorker(c, p, updates) }.doWork()

    private fun announced(version: String) = context.getString(R.string.data_notif_update_title, version)

    @Test
    fun `a new version succeeds and posts one notification, not again on the next day`() = runTest {
        val c = check()
        assertEquals(Result.success(), c.work())
        assertIs<UpdateState.Available>(c.updates.state.value)
        assertEquals(listOf(announced("0.1.5"), context.getString(R.string.data_notif_update_text)), context.postedTexts())
        assertEquals("0.1.5", c.graph.updateCache.value.notifiedVersion)
        // The user swiped it away; the next day's check (a 304 now) doesn't post it again.
        context.getSystemService(android.app.NotificationManager::class.java).cancelAll()
        assertEquals(Result.success(), c.work())
        assertEquals(2, c.graph.requests.size)
        assertEquals(emptyList(), context.postedTexts())
    }

    @Test
    fun `with the setting off it succeeds without asking GitHub or posting`() = runTest {
        val c = check(on = false)
        assertEquals(Result.success(), c.work())
        assertTrue(c.graph.requests.isEmpty())
        assertEquals(emptyList(), context.postedTexts())
    }

    @Test
    fun `up to date succeeds and posts nothing`() = runTest {
        val c = check(latest = fixture.replace("0.1.5", "0.1.4"))
        assertEquals(Result.success(), c.work())
        assertEquals(UpdateState.UpToDate("0.1.4"), c.updates.state.value)
        assertEquals(emptyList(), context.postedTexts())
    }

    @Test
    fun `a skipped version succeeds and posts nothing`() = runTest {
        val c = check()
        c.updates.skip("0.1.5")
        assertEquals(Result.success(), c.work())
        assertTrue(assertIs<UpdateState.Available>(c.updates.state.value).skipped)
        assertEquals(emptyList(), context.postedTexts())
    }

    @Test
    fun `no network, a server error or a rate limit succeeds and waits for the next day`() = runTest {
        val c = check()
        c.graph.http = { throw IOException("Unable to resolve host") }
        assertEquals(Result.success(), c.work())
        assertEquals(UpdateState.Failed(UpdateProblem.NoNetwork, null), c.updates.state.value)
        c.graph.http = { respond("oops", HttpStatusCode.BadGateway) }
        assertEquals(Result.success(), c.work())
        assertEquals(UpdateState.Failed(UpdateProblem.Server(502), null), c.updates.state.value)
        c.graph.http = { respond("{}", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "60")) }
        assertEquals(Result.success(), c.work())
        assertIs<UpdateProblem.RateLimited>(assertIs<UpdateState.Failed>(c.updates.state.value).problem)
        assertEquals(emptyList(), context.postedTexts())
    }
}
