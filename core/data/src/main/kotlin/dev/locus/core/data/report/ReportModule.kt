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
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.plugins.timeout
import io.ktor.http.ContentType
import io.ktor.http.contentType
import javax.inject.Singleton

/** [ReplyReporter]'s parts: the app's HTTP client, Android's network state, Activity. */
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
        http: HttpClient,
        conversations: ConversationRepository,
    ): ReplyReporter = ReplyReporter(
        build = store,
        appVersion = update.versionName,
        settings = settings,
        transport = { url, json ->
            http.post(url) {
                contentType(ContentType.Application.Json)
                setBody(json)
                timeout { requestTimeoutMillis = TIMEOUT_MS }
            }.status.value
        },
        online = { isOnline(context) },
        record = { conversations.record(it) },
    )

    private fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        return caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private const val TIMEOUT_MS = 20_000L
}
