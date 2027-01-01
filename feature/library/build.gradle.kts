plugins {
    alias(libs.plugins.locus.android.feature)
}

android {
    namespace = "dev.locus.feature.library"
}

dependencies {
    implementation(projects.core.agent)
    implementation(projects.core.integrations)
    implementation(projects.core.linux)
    implementation(projects.core.ui)
    implementation(libs.markdown.renderer.m3)
    implementation(libs.androidx.activity.compose)
}
