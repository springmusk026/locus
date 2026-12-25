package dev.locus.core.data.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dev.locus.core.llm.NetworkSwitches
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowNetworkCapabilities
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the platform's callbacks mean for a request that waits for the network (docs/design/stream-timeouts.md). */
@RunWith(RobolectricTestRunner::class)
// Off, so that Conscrypt isn't left as the first security provider for the tests after this one (TestSshServer).
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = android.app.Application::class)
class DefaultNetworkWatcherTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val switches = NetworkSwitches()

    private fun capabilities(suspended: Boolean): NetworkCapabilities = ShadowNetworkCapabilities.newInstance().also {
        if (suspended) shadowOf(it).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
        else shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
    }

    private fun register(): Pair<ConnectivityManager.NetworkCallback, Network> {
        val network = checkNotNull(manager.activeNetwork)
        DefaultNetworkWatcher.register(context, switches)
        return shadowOf(manager).networkCallbacks.single() to network
    }

    @Test
    fun `losing the network and a phone without signal both say there is none`() {
        val (callback, network) = register()
        callback.onAvailable(network)
        assertTrue(switches.online.value)

        callback.onCapabilitiesChanged(network, capabilities(suspended = true))
        assertFalse(switches.online.value, "a tunnel: the network is there and carries nothing")
        callback.onCapabilitiesChanged(network, capabilities(suspended = false))
        assertTrue(switches.online.value)
        assertEquals(0, switches.generation.value, "still the same network")

        callback.onLost(network)
        assertFalse(switches.online.value)
        callback.onAvailable(network)
        assertTrue(switches.online.value)
    }

    @Test
    fun `starting in airplane mode counts as no network`() {
        shadowOf(manager).setDefaultNetworkActive(false)
        shadowOf(manager).setActiveNetworkInfo(null)
        DefaultNetworkWatcher.register(context, switches)
        assertFalse(switches.online.value)
    }
}
