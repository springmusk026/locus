plugins {
    alias(libs.plugins.locus.android.library)
    alias(libs.plugins.locus.hilt)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.locus.core.backup"
    // AutoBackupWorkerTest reads this module's strings.
    testOptions { unitTests.isIncludeAndroidResources = true }
}

// Backup and restore (docs/design/backup.md). Above :core:data, which never depends on it.
dependencies {
    implementation(projects.core.data)
    implementation(projects.core.agent)
    implementation(projects.core.database)
    implementation(projects.core.datastore)
    // Cleans a copy of the database and checks a restored one (the same bundled build Room uses).
    implementation(libs.androidx.sqlite.bundled)
    // Streaming AEAD for encrypted backups; the same tink-android core/datastore uses.
    implementation(libs.tink.android)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(projects.core.testing)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.work.testing)
}

// Local unit tests run on the desktop JVM, where the Android build of the bundled SQLite has no native
// library to load. Its desktop build (the same version, the same SQLite, with macOS and Linux natives)
// replaces it on the unit-test classpath only, so RestoredDatabaseCheckTest runs the engine the app ships.
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("androidx.sqlite:sqlite-bundled-android"))
            .using(module("androidx.sqlite:sqlite-bundled-jvm:${libs.versions.sqliteBundled.get()}"))
            .because("unit tests load the desktop SQLite natives")
    }
}

// Robolectric at SDK 36 reaches into FileDescriptor internals on JDK 17+ (the flags app/build.gradle.kts gives its tests).
tasks.withType<Test>().configureEach {
    jvmArgs("--add-exports=java.base/jdk.internal.access=ALL-UNNAMED", "--add-opens=java.base/java.io=ALL-UNNAMED")
}
