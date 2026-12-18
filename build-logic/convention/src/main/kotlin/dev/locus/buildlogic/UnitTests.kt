package dev.locus.buildlogic

import java.time.Duration
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.withType

/**
 * `./gradlew unitTests` runs every module's JVM unit tests: an Android module's debug unit tests
 * (`testDebugUnitTest`, never the release ones), a pure-Kotlin module's `test`. Each convention plugin
 * registers it, so a new module is covered as soon as it applies one, and CI and the release workflow
 * run this name instead of a hand-written list of modules (docs/TESTING.md). The root project has no
 * task of its own: Gradle runs the task of that name in every module.
 */
const val UNIT_TESTS_TASK = "unitTests"

/**
 * The longest one module's test task may run, in minutes. The slowest (feature:chat with its screenshot
 * renders) takes a few minutes on CI's runners; a deadlocked test (a latch, a socket, a process that never
 * exits) would otherwise hold the runner until the job's 45-minute limit, and a killed job uploads no
 * report. Gradle stops the task at this bound and the job still uploads its reports.
 * `-Plocus.testTimeoutMinutes=N` overrides it, e.g. on a slow machine.
 */
const val TEST_TIMEOUT_MINUTES = 20L

internal fun Project.registerUnitTests(testTask: String) {
    tasks.register(UNIT_TESTS_TASK) {
        group = "verification"
        description = "Runs this module's JVM unit tests ($testTask)."
        dependsOn(testTask)
    }
    val minutes = providers.gradleProperty("locus.testTimeoutMinutes").map(String::toLong).orElse(TEST_TIMEOUT_MINUTES)
    // Unit-test tasks only (testDebugUnitTest, test…): :bench:bench is a Test task too, and a real benchmark run
    // takes longer than this by design.
    tasks.withType<Test>().matching { it.name.startsWith("test") }.configureEach {
        timeout.set(minutes.map(Duration::ofMinutes))
    }
}
