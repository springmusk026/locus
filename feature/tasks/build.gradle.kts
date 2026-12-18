plugins {
    alias(libs.plugins.locus.android.feature)
}

android {
    namespace = "dev.locus.feature.tasks"
}

dependencies {
    implementation(projects.core.agent)
    implementation(libs.androidx.activity.compose)
}
