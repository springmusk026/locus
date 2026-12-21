plugins {
    alias(libs.plugins.locus.android.library)
    alias(libs.plugins.locus.hilt)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.locus.core.data"
    defaultConfig {
        // Keep rules for libraries this module brings that ship none (sshlib's JCA provider).
        consumerProguardFiles("consumer-rules.pro")
    }
    // The Robolectric worker and service tests read this module's strings.
    testOptions { unitTests.isIncludeAndroidResources = true }
}

dependencies {
    // implementation, not api: a module that uses these declares them itself, so a change in one of
    // them recompiles only the modules that use it.
    implementation(projects.core.agent)
    implementation(projects.core.browser)
    implementation(projects.core.linux)
    implementation(projects.core.ondevice)
    api(projects.core.model)
    implementation(projects.core.database)
    // The memory search index's SQLite (the same bundled build Room uses).
    implementation(libs.androidx.sqlite.bundled)
    implementation(projects.core.datastore)
    // Streaming AEAD for encrypted backups (docs/design/backup.md); the same tink-android core/datastore uses.
    implementation(libs.tink.android)
    implementation(libs.androidx.datastore)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.mcp.client)
    implementation(libs.androidx.javascriptengine)
    implementation(libs.androidx.concurrent.futures.ktx)
    // sshlib depends on JVM Tink; the app already ships tink-android (same version, same API).
    implementation(libs.sshlib) { exclude(group = "com.google.crypto.tink", module = "tink") }
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.lifecycle.process)
    api(libs.androidx.work.runtime)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.mock)
    testImplementation(projects.core.testing)
    // An in-process SSH and SFTP server for remote execution tests, as the benchmark uses (bench/FixtureSsh.kt).
    testImplementation(libs.sshd.core)
    testImplementation(libs.sshd.sftp)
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
// Robolectric also brings BouncyCastle, which Apache SSHD would register on its own and use for the SSH test
// server's host key; the remote-execution tests keep the JDK's providers, as before.
tasks.withType<Test>().configureEach {
    jvmArgs("--add-exports=java.base/jdk.internal.access=ALL-UNNAMED", "--add-opens=java.base/java.io=ALL-UNNAMED")
    systemProperty("org.apache.sshd.security.provider.BC.enabled", "false")
}
