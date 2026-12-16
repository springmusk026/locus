package dev.locus.store.play

import android.content.Context
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.locus.core.data.updates.StoreUpdates
import javax.inject.Singleton

/**
 * Fills core:data's `Optional<StoreUpdates>` in the Play build. Building it calls nothing on Play: the
 * manager is created, and Play is only asked once the coordinator's gate allows it.
 */
@Module
@InstallIn(SingletonComponent::class)
object PlayStoreModule {
    @Provides
    @Singleton
    fun storeUpdates(@ApplicationContext context: Context): StoreUpdates = PlayStoreUpdates(AppUpdateManagerFactory.create(context))
}
