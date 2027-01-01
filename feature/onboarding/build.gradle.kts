plugins {
    alias(libs.plugins.locus.android.feature)
}

android {
    namespace = "dev.locus.feature.onboarding"
}

dependencies {
    implementation(projects.core.agent)
    implementation(projects.core.integrations)
    implementation(projects.core.linux)
    implementation(projects.core.llm)
    implementation(projects.core.ondevice)
    implementation(projects.core.remote)
    implementation(projects.core.ui)
    implementation(libs.androidx.activity.compose)
}
