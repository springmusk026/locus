plugins {
    alias(libs.plugins.locus.android.feature)
}

android {
    namespace = "dev.locus.feature.settings"
}

dependencies {
    // SiteLoginStore, the saved logins' screen's store, is core:browser's SiteLogins.
    implementation(projects.core.browser)
    implementation(projects.core.agent)
    implementation(projects.core.backup)
    implementation(projects.core.integrations)
    implementation(projects.core.linux)
    implementation(projects.core.ondevice)
    implementation(projects.core.remote)
    implementation(projects.core.llm)
    implementation(projects.core.ui)
    // Release notes in About's update card, with the app's Markdown renderer.
    implementation(projects.core.markdown)
    implementation(libs.androidx.activity.compose)
}
