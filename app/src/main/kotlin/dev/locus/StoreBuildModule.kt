package dev.locus

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.locus.core.data.store.StoreBuild

/** What core and the features need to know about the store this build is for (docs/research/google-play.md §9). */
@Module
@InstallIn(SingletonComponent::class)
object StoreBuildModule {
    @Provides
    fun storeBuild(): StoreBuild = StoreBuild(
        reportUrl = BuildConfig.REPORT_URL,
        privacyUrl = BuildConfig.PRIVACY_URL,
        chatGptPlanOffered = BuildConfig.CHATGPT_PLAN_OFFERED,
    )
}
