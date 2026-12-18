plugins {
    alias(libs.plugins.locus.android.library)
    alias(libs.plugins.locus.hilt)
}

android {
    namespace = "dev.locus.core.linux"
}

dependencies {
    api(projects.core.agent)
    implementation(libs.kotlinx.coroutines.android)
    // Whether Locus is in the background when a Linux process is killed (AndroidKill).
    implementation(libs.androidx.lifecycle.process)
    testImplementation(libs.kotlinx.coroutines.test)
}
