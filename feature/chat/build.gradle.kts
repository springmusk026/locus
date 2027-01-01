plugins {
    alias(libs.plugins.locus.android.feature)
}

android {
    namespace = "dev.locus.feature.chat"
}

dependencies {
    implementation(projects.core.agent)
    // BackupReminder: whether Home may still remind the user to back up.
    implementation(projects.core.backup)
    implementation(projects.core.integrations)
    implementation(projects.core.browser)
    implementation(projects.core.linux)
    implementation(projects.core.llm)
    implementation(projects.core.ondevice)
    implementation(projects.core.remote)
    implementation(projects.core.ui)
    implementation(projects.core.markdown)
    implementation(libs.markdown.renderer.m3)
    implementation(libs.markdown.renderer.code)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
}
