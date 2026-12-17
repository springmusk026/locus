package dev.locus

import android.app.Application
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertTrue

/**
 * "No analytics" (#575): Android WebView sends its own usage and crash metrics to Google unless the app opts
 * out, and Locus shows web pages in the agent's browser, artifacts and viewers. The opt-out is in the manifest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WebViewMetricsTest {
    @Test
    fun `the app opts out of WebView's metrics`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val info = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
        assertTrue(info.metaData?.getBoolean("android.webkit.WebView.MetricsOptOut", false) == true)
    }
}
