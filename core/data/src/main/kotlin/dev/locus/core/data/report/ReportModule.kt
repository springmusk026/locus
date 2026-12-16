package dev.locus.core.data.report

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.store.StoreBuild
import dev.locus.core.data.updates.UpdateBuild
import okhttp3.OkHttpClient
import javax.inject.Singleton

/** [ReplyReporter]'s parts: the app's OkHttp client (redirects off), Android's network state, Activity. */
@Module
@InstallIn(SingletonComponent::class)
internal object ReportModule {
    @Provides
    @Singleton
    fun replyReporter(
        @ApplicationContext context: Context,
        store: StoreBuild,
        update: UpdateBuild,
        settings: SettingsRepository,
        okHttp: OkHttpClient,
        conversations: ConversationRepository,
    ): ReplyReporter = ReplyReporter(
        build = store,
        appVersion = update.versionName,
        settings = settings,
        transport = OkHttpReportTransport(okHttp),
        online = { isOnline(context) },
        record = { conversations.record(it) },
    )

    private fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        return caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }
}
