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

// core:data keeps its engine modules to itself, so this module's compile classpath no longer sees the newer
// androidx versions they bring and would fall back to the older ones app-update and Hilt ask for. Compile
// against the versions that ship (each component's runtime classpath, unit tests included), as before.
androidComponents {
    onVariants { variant ->
        variant.components.forEach { it.compileConfiguration.shouldResolveConsistentlyWith(it.runtimeConfiguration) }
    }
}

dependencies {
    implementation(projects.core.data)
    // Not in gradle/libs.versions.toml on purpose: F-Droid's scanner reads version catalogs, and its
    // recipe deletes this folder, so the coordinate lives here and goes with it. 2.1.0 is the newest
    // (maven.google.com, 2023-05-22) and is required for apps targeting Android 14+. No -ktx: its POM
    // pulls fragment 1.1.0 and coroutines 1.5; TaskAwait.kt is the adapter instead.
    implementation("com.google.android.play:app-update:2.1.0")
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
}

// Robolectric at SDK 36 reaches into FileDescriptor internals on JDK 17+ (the flags app/build.gradle.kts gives its tests).
tasks.withType<Test>().configureEach {
    jvmArgs("--add-exports=java.base/jdk.internal.access=ALL-UNNAMED", "--add-opens=java.base/java.io=ALL-UNNAMED")
}
