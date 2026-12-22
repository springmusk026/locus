package dev.locus.feature.settings

import dev.locus.core.data.updates.Release
import dev.locus.core.data.updates.UpdateAvailability
import dev.locus.core.data.updates.UpdateInfo
import dev.locus.core.data.updates.UpdateProblem
import dev.locus.core.data.updates.UpdateState
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What Settings → About & privacy → Updates says in each state. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UpdatesWordsTest {
    private val res: Resources get() = ApplicationProvider.getApplicationContext<Context>().resources

    private val relative = { _: Long, _: Long -> "5 minutes ago" }
    private val info = UpdateInfo(UpdateAvailability.Available, enabled = true, checkedAt = 1000, installedVersion = "0.1.4")
    private val release = Release(tag = "v0.1.5")

    @Test fun `the status line covers every state`() {
        assertEquals("Checking GitHub…", updateStatusLine(res, info, UpdateState.Checking, 2000, relative))
        assertEquals("Up to date (0.1.4) · checked 5 minutes ago", updateStatusLine(res, info, UpdateState.UpToDate("0.1.4"), 2000, relative))
        assertEquals("No release published yet · checked 5 minutes ago", updateStatusLine(res, info, UpdateState.UpToDate(null), 2000, relative))
        assertEquals("0.1.5 available · checked 5 minutes ago", updateStatusLine(res, info, UpdateState.Available(release, false), 2000, relative))
        assertEquals("0.1.5 skipped · checked 5 minutes ago", updateStatusLine(res, info, UpdateState.Available(release, true), 2000, relative))
        assertEquals("Beta 0.2.0-beta.1 available · checked 5 minutes ago", updateStatusLine(res, info, UpdateState.Available(Release(tag = "v0.2.0-beta.1", prerelease = true), false), 2000, relative))
        assertEquals("Updating to 0.1.5", updateStatusLine(res, info, UpdateState.Downloading(release, 1, 2), 2000, relative))
        assertEquals("Checked 5 minutes ago", updateStatusLine(res, info, UpdateState.Failed(UpdateProblem.NoNetwork, null), 2000, relative))
        assertEquals("Waiting for Wi-Fi to check", updateStatusLine(res, info.copy(checkedAt = 0), UpdateState.Idle, 2000, relative))
        assertEquals("Not checked yet", updateStatusLine(res, info.copy(checkedAt = 0, enabled = false), UpdateState.Idle, 2000, relative))
    }

    @Test fun `builds that can't update themselves say why`() {
        assertNull(availabilityNote(res, UpdateAvailability.Available))
        assertTrue(availabilityNote(res, UpdateAvailability.DebugBuild)!!.startsWith("Debug build: updates come from your own builds"))
        assertTrue(availabilityNote(res, UpdateAvailability.FromStore("F-Droid"))!!.contains("F-Droid"))
        assertTrue(availabilityNote(res, UpdateAvailability.DisabledInBuild)!!.contains("doesn't check"))
    }

    @Test fun `each problem has its own message, and the key mismatch links to backup`() {
        val time = { _: Long -> "14:05" }
        assertTrue(problemMessage(res, UpdateProblem.SignatureMismatch, time).contains("Settings → Backup & restore"))
        assertTrue(problemMessage(res, UpdateProblem.ChecksumMismatch, time).contains("deleted"))
        assertTrue(problemMessage(res, UpdateProblem.InstallNotAllowed, time).contains("Allow from this source"))
        assertTrue(problemMessage(res, UpdateProblem.RateLimited(0), time).contains("14:05"))
        assertTrue(problemMessage(res, UpdateProblem.NoNetwork, time).contains("connection"))
        assertEquals("Android couldn't install the update.", problemMessage(res, UpdateProblem.InstallFailed(null), time))
        assertEquals("GitHub answered with an error (HTTP 502). Try again later.", problemMessage(res, UpdateProblem.Server(502), time))
    }

    @Test fun `a developer verification block says so, and a real cancel still reads as a cancel`() {
        val time = { _: Long -> "14:05" }
        fun words(problem: UpdateProblem) = problemMessage(res, problem, time)
        val cancelled = words(UpdateProblem.InstallCancelled)
        assertTrue(cancelled.contains("cancelled"))
        assertFalse(cancelled.contains("block", ignoreCase = true))
        assertFalse(cancelled.contains("developer", ignoreCase = true))

        assertTrue(words(UpdateProblem.VerificationBlocked).startsWith("Android couldn't confirm that this version comes from a developer registered with Google"))
        assertTrue(words(UpdateProblem.VerificationBlocked).contains("24 hours"))
        assertTrue(words(UpdateProblem.VerificationNoNetwork).contains("Connect to the internet and try again. The download is kept."))
        assertTrue(words(UpdateProblem.VerificationUnknown).contains("didn't say why"))
        assertTrue(words(UpdateProblem.InstallBlocked).contains("If your work or school manages this phone, ask them."))
        for (blocked in listOf(UpdateProblem.VerificationBlocked, UpdateProblem.VerificationNoNetwork, UpdateProblem.VerificationUnknown, UpdateProblem.InstallBlocked)) {
            assertFalse(words(blocked).contains("cancel", ignoreCase = true), "$blocked")
        }

        // The one Android can't tell apart says both.
        val either = words(UpdateProblem.InstallCancelledOrBlocked)
        assertTrue(either.contains("cancelled"))
        assertTrue(either.contains("blocked"))
        assertTrue(either.contains("this Android version doesn't say which"))
        assertTrue(either.endsWith("The download is kept."))
    }

    @Test fun `download progress reads in megabytes`() {
        assertEquals("1.5 of 17.1 MB", downloadProgress(res, 1_500_000, 17_053_000))
        assertEquals("0.3 MB", downloadProgress(res, 300_000, -1))
    }

    @Test fun `the Play build's status line follows Play, and a restart waiting for a task says so`() {
        fun line(state: dev.locus.core.data.updates.StoreUpdateState, busy: Boolean = false, restart: dev.locus.core.data.updates.StoreRestart = dev.locus.core.data.updates.StoreRestart.None) =
            storeStatusLine(res, StoreUpdatesUi(state, busy, restart))
        assertEquals("Up to date · checked by Google Play", line(dev.locus.core.data.updates.StoreUpdateState.UpToDate))
        assertEquals("A new version is available", line(dev.locus.core.data.updates.StoreUpdateState.Available(versionCode = 110)))
        assertEquals("Google Play is downloading the update", line(dev.locus.core.data.updates.StoreUpdateState.Downloading(1, 2)))
        assertEquals("Update ready: restart to install", line(dev.locus.core.data.updates.StoreUpdateState.Downloaded))
        assertEquals("Update paused", line(dev.locus.core.data.updates.StoreUpdateState.Stalled))
        assertEquals(
            "Update ready: Locus restarts when your task finishes",
            line(dev.locus.core.data.updates.StoreUpdateState.Downloaded, busy = true, restart = dev.locus.core.data.updates.StoreRestart.WaitingForTask),
        )
    }

    @Test fun `each Play problem says what to do`() {
        assertTrue(storeProblemMessage(res, dev.locus.core.data.updates.StoreUpdateProblem.NotOwned).contains("wasn't installed from Google Play"))
        assertTrue(storeProblemMessage(res, dev.locus.core.data.updates.StoreUpdateProblem.StoreMissing).contains("Play Store app"))
        assertTrue(storeProblemMessage(res, dev.locus.core.data.updates.StoreUpdateProblem.Unavailable).contains("Play Store app"))
        assertTrue(storeProblemMessage(res, dev.locus.core.data.updates.StoreUpdateProblem.Failed(-100)).contains("-100"))
    }
}
