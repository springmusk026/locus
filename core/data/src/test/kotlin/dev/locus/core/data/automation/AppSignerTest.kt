package dev.locus.core.data.automation

import android.app.Application
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadow.api.Shadow
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** "Always allow" stays with the app it was given to (#687). */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class AppSignerTest {
    private val packages = RuntimeEnvironment.getApplication().packageManager
    private val pkg = "net.dinglisch.android.taskerm"

    private fun install(vararg signers: String, past: List<String> = emptyList()): AppSigner? {
        val info = Shadow.newInstanceOf(SigningInfo::class.java)
        shadowOf(info).setSignatures(signers.map(::Signature).toTypedArray())
        if (past.isNotEmpty()) shadowOf(info).setPastSigningCertificates((past + signers).map(::Signature).toTypedArray())
        @Suppress("DEPRECATION") // read for an app with several signers
        shadowOf(packages).installPackage(PackageInfo().apply { packageName = pkg; signingInfo = info; signatures = signers.map(::Signature).toTypedArray() })
        return AppSigner.of(packages, pkg)
    }

    @Test
    fun `an update keeps always, another app under the same name is asked about`() {
        val first = assertNotNull(install("aa01"))
        fun always(now: AppSigner?) = AutomationAccess.remembered(true, first.current, now)
        assertEquals(true, always(install("aa01")))
        // The developer moved to a new key, proving the old one.
        assertEquals(true, always(install("bb02", past = listOf("aa01"))))
        assertNull(always(install("cc03")))
        assertNull(always(install("aa01", "cc03")))
        assertNull(always(null))
        assertNotEquals(first, install("cc03"))
    }

    @Test
    @Config(sdk = [27])
    fun `below Android 9 every certificate has to be the same`() {
        @Suppress("DEPRECATION")
        fun signed(vararg by: String): AppSigner? {
            shadowOf(packages).installPackage(PackageInfo().apply { packageName = pkg; signatures = by.map(::Signature).toTypedArray() })
            return AppSigner.of(packages, pkg)
        }
        val first = assertNotNull(signed("aa01"))
        assertEquals(true, AutomationAccess.remembered(true, first.current, signed("aa01")))
        assertNull(AutomationAccess.remembered(true, first.current, signed("cc03")))
        assertNull(AutomationAccess.remembered(true, first.current, signed("aa01", "cc03")))
    }

    @Test
    fun `never always counts, and so does an always from before signers were saved`() {
        val app = AppSigner("a")
        assertEquals(false, AutomationAccess.remembered(false, null, app))
        assertEquals(false, AutomationAccess.remembered(false, "other", null))
        assertEquals(true, AutomationAccess.remembered(true, null, app))
        assertNull(AutomationAccess.remembered(null, null, app))
    }

    @Test
    fun `an app Android doesn't show has no signer`() = assertNull(AppSigner.of(packages, "org.example.hidden"))
}
