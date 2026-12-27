package dev.locus.core.data.updates

import android.app.Application
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.util.ReflectionHelpers
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The installer's commit result read for Google's developer verification (PackageInstaller, API 36.1). */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class DeveloperVerificationTest {
    private fun result(reason: Int? = null) = Intent().apply {
        putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_ABORTED)
        if (reason != null) putExtra(PackageInstaller.EXTRA_DEVELOPER_VERIFICATION_FAILURE_REASON, reason)
    }

    @Test fun `no reason where Android gives one means verification didn't stop it`() {
        assertEquals(DeveloperVerification.NotReported, developerVerification(result(), reported = true))
    }

    @Test fun `each documented reason maps to its own answer`() {
        assertEquals(
            DeveloperVerification.Blocked,
            developerVerification(result(PackageInstaller.DEVELOPER_VERIFICATION_FAILED_REASON_DEVELOPER_BLOCKED), reported = true),
        )
        assertEquals(
            DeveloperVerification.NoNetwork,
            developerVerification(result(PackageInstaller.DEVELOPER_VERIFICATION_FAILED_REASON_NETWORK_UNAVAILABLE), reported = true),
        )
    }

    @Test fun `a reason of 0 is UNKNOWN, not a missing extra`() {
        assertEquals(0, PackageInstaller.DEVELOPER_VERIFICATION_FAILED_REASON_UNKNOWN)
        assertEquals(DeveloperVerification.Unknown, developerVerification(result(0), reported = true))
    }

    @Test fun `a reason Locus doesn't know is unknown`() {
        assertEquals(DeveloperVerification.Unknown, developerVerification(result(9), reported = true))
    }

    @Test fun `older Android can't tell, whatever the intent holds`() {
        assertEquals(DeveloperVerification.CannotTell, developerVerification(result(), reported = false))
        assertEquals(
            DeveloperVerification.CannotTell,
            developerVerification(result(PackageInstaller.DEVELOPER_VERIFICATION_FAILED_REASON_DEVELOPER_BLOCKED), reported = false),
        )
    }

    @Test fun `Android 36 reports a reason only from 36_1`() {
        val real = Build.VERSION.SDK_INT_FULL
        try {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT_FULL", Build.VERSION_CODES_FULL.BAKLAVA)
            assertFalse(androidReportsDeveloperVerification())
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT_FULL", Build.VERSION_CODES_FULL.BAKLAVA_1)
            assertTrue(androidReportsDeveloperVerification())
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT_FULL", real)
        }
    }

    /** `SDK_INT_FULL` doesn't exist there, so reading it would crash the receiver. */
    @Test
    @Config(sdk = [29])
    fun `Android before 36 is asked nothing it doesn't have`() {
        assertFalse(androidReportsDeveloperVerification())
        assertEquals(DeveloperVerification.CannotTell, developerVerification(result(), androidReportsDeveloperVerification()))
    }
}
