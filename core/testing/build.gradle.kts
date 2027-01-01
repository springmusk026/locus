plugins {
    alias(libs.plugins.locus.android.library)
}

android {
    namespace = "dev.locus.core.testing"
}

/**
 * Test doubles shared by unit tests (testImplementation only, never shipped): an in-memory database
 * and DataStore, a Context that only answers for directories, a Main dispatcher rule, and TestGraph,
 * which wires the real repositories and runners on top of them.
 */
dependencies {
    api(projects.core.data)
    // TestGraph hands out the engines themselves (the agent's tools, Linux, the browser, on-device models).
    api(projects.core.agent)
    api(projects.core.browser)
    api(projects.core.linux)
    api(projects.core.ondevice)
    api(projects.core.remote)
    api(projects.core.database)
    api(projects.core.datastore)
    api(libs.junit)
    api(libs.kotlin.test)
    api(libs.kotlinx.coroutines.test)
    api(libs.ktor.client.mock)
    // The OkHttpClient the MCP clients are built from, as in the app.
    implementation(libs.ktor.client.okhttp)
    implementation(libs.javax.inject)
    implementation(libs.androidx.lifecycle.viewModel)
    // WorkerTesting.kt only; a module that calls it has both on its own test classpath.
    compileOnly(libs.androidx.work.testing)
    compileOnly(libs.robolectric)
}
