// Google Play's in-app updates (docs/design/updates.md, "Play build"). Only the Play build includes this
// module (settings.gradle.kts, `-Plocus.store=play`), so the GitHub and F-Droid builds never resolve the
// Play library and their APKs hold no com.google.android.play or com.google.android.gms classes
// (tools/check_no_play_services.py; F-Droid's recipe removes this folder before its scan, docs/FDROID.md).
plugins {
    alias(libs.plugins.locus.android.library)
    alias(libs.plugins.locus.hilt)
}

android {
    namespace = "dev.locus.store.play"
    testOptions {
        // FakeAppUpdateManager needs a Context (Robolectric).
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(projects.core.data)
    implementation(libs.play.appUpdate)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
}

// Robolectric at SDK 36 reaches into FileDescriptor internals on JDK 17+ (the flags app/build.gradle.kts gives its tests).
tasks.withType<Test>().configureEach {
    jvmArgs("--add-exports=java.base/jdk.internal.access=ALL-UNNAMED", "--add-opens=java.base/java.io=ALL-UNNAMED")
}
