plugins {
    alias(libs.plugins.locus.android.feature)
}

android {
    namespace = "dev.locus.feature.analytics"
}

dependencies {
    implementation(projects.core.llm)
}
