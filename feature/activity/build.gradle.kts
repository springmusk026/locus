plugins {
    alias(libs.plugins.locus.android.feature)
}

android {
    namespace = "dev.locus.feature.activity"
}

dependencies {
    // ConversationRepository is core:agent's TranscriptStore.
    implementation(projects.core.agent)
    implementation(libs.androidx.activity.compose)
}
