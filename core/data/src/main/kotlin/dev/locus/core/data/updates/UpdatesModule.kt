package dev.locus.core.data.updates

import android.content.Context
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStoreFile
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.agent.ExternalRuns
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.di.IoDispatcher
import dev.locus.core.data.repository.SettingsRepository
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import java.util.Optional
import javax.inject.Provider
import javax.inject.Singleton

/**
 * The store's in-app updates: bound only by the Play build's `:store:play` module, so every other
 * build gets an empty Optional and no store library (docs/design/updates.md, "Play build").
 */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class StoreUpdatesOptionalModule {
    @BindsOptionalOf
    abstract fun storeUpdates(): StoreUpdates
}

/** The update check's parts; [UpdateBuild] comes from the app module (its BuildConfig). */
@Module
@InstallIn(SingletonComponent::class)
internal object UpdatesModule {
    /** One DataStore per file: the GitHub check and the store's prompt-once share `updates.json`. */
    @Provides
    @Singleton
    fun updateCache(@ApplicationContext context: Context): UpdateCacheStore = DataStoreUpdateCache(
        DataStoreFactory.create(
            serializer = UpdateCacheSerializer,
            // It's only a cache: an unreadable one starts over.
            corruptionHandler = ReplaceFileCorruptionHandler { UpdateCache() },
            produceFile = { context.dataStoreFile("updates.json") },
        ),
    )

    @Provides
    @Singleton
    fun storeUpdateCoordinator(
        @ApplicationContext context: Context,
        store: Optional<Provider<StoreUpdates>>,
        build: UpdateBuild,
        runner: Provider<AgentRunner>,
        external: Provider<ExternalRuns>,
        appLock: Provider<AppLock>,
        cache: UpdateCacheStore,
        @ApplicationScope scope: CoroutineScope,
    ): StoreUpdateCoordinator {
        val allowed = StoreUpdateCoordinator.gate(store.isPresent, build.debug, if (store.isPresent) AndroidUpdatePlatform(context).storeInstaller() else null)
        // Other builds, and a Play build that Play didn't install, get an inert coordinator: nothing built, nothing asked.
        if (!allowed) return StoreUpdateCoordinator(null, { false }, emptyFlow(), { false }, cache, scope)
        val agents = runner.get()
        val externalRuns = external.get()
        return StoreUpdateCoordinator(
            updates = store.get().get(),
            // The same inputs AgentService counts for its "working" notification.
            busyNow = { agents.activeCount > 0 || externalRuns.active.value.isNotEmpty() },
            busyChanges = combine(agents.states, externalRuns.active) { a, b -> a to b },
            foreground = { ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
            cache = cache,
            scope = scope,
            locked = appLock.get().status.map { it?.appLocked == true },
        )
    }

    @Provides
    @Singleton
    fun updates(
        @ApplicationContext context: Context,
        settings: SettingsRepository,
        http: HttpClient,
        build: UpdateBuild,
        cache: UpdateCacheStore,
        @ApplicationScope scope: CoroutineScope,
        @IoDispatcher io: CoroutineDispatcher,
    ): Updates = Updates(
        settings = settings,
        source = ReleaseSource(http),
        cache = cache,
        work = WorkManagerUpdateWork(context),
        platform = AndroidUpdatePlatform(context),
        build = build,
        scope = scope,
        io = io,
        packageName = context.packageName,
    )
}
