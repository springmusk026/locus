package dev.locus.core.data.network

import android.content.Context
import android.net.ConnectivityManager
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton

/** Whether the network Android uses now costs the user per byte; replaced in tests. */
fun interface NetworkMetering {
    /** True on mobile data, a metered Wi-Fi or a hotspot; false when unmetered or offline (nothing downloads then). */
    fun isMetered(): Boolean

    companion object {
        /** Never metered (tests, and anywhere there's no phone to ask). */
        val Unmetered = NetworkMetering { false }
    }
}

/**
 * Asks the platform at the moment of the question: `ConnectivityManager.isActiveNetworkMetered`, which
 * also counts a network that's temporarily not metered (`NET_CAPABILITY_TEMPORARILY_NOT_METERED`) as
 * unmetered. With no default network it says metered; here that's offline, which asks nothing (apk
 * update fails and says so).
 */
@Singleton
class AndroidNetworkMetering @Inject constructor(@param:ApplicationContext private val context: Context) : NetworkMetering {
    override fun isMetered(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        // A missing permission or a dead binder reads as unmetered: the download then asks nothing more than before.
        return runCatching { cm.activeNetwork != null && cm.isActiveNetworkMetered }.getOrDefault(false)
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class NetworkMeteringModule {
    @Binds
    abstract fun bindNetworkMetering(impl: AndroidNetworkMetering): NetworkMetering
}
