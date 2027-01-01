package dev.locus.buildlogic

import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension
import org.gradle.api.Project
import org.gradle.kotlin.dsl.apply
import org.gradle.kotlin.dsl.configure

/**
 * Name of the Kover report variant that holds every module's JVM unit tests: Android modules
 * contribute their `debug` build type, pure-Kotlin modules their `jvm` target. The root project
 * merges them, so `./gradlew :koverHtmlReportUnit` gives one report without running release tests.
 */
const val KOVER_VARIANT = "unit"

/**
 * The lowest line coverage, in percent, that the merged [KOVER_VARIANT] report may show:
 * `./gradlew unitTests :koverVerifyUnit` fails below it (CI's unit-tests job runs it). Set just under
 * the coverage measured on main when it was added (docs/TESTING.md, "Coverage"); raise it as tests
 * are added, never lower it to make a change pass.
 */
const val KOVER_MIN_LINE_COVERAGE = 59

/**
 * Line-coverage floors, in percent, for single modules' own reports (each module's tests on its own
 * code): the code a user's data depends on (the agent, backups, the repositories, the integrations, SSH and folder sync, Linux's install and updates)
 * can't lose its tests behind the merged [KOVER_MIN_LINE_COVERAGE]. The root's `:koverVerifyUnit` runs
 * these modules' checks too. Set under the coverage measured when each was added (docs/design/ci.md,
 * "Coverage bound"); raise them as tests are added, never lower one to make a change pass.
 */
val KOVER_MODULE_MIN_LINE_COVERAGE = mapOf(
    ":core:agent" to 93,
    ":core:backup" to 91,
    ":core:data" to 76,
    ":core:integrations" to 92,
    ":core:linux" to 53,
    ":core:remote" to 75,
)

/**
 * Generated code that tests can't meaningfully reach (DI factories, Room implementations,
 * Compose singletons). Wildcards per the Kover filter DSL: `*` and `?`.
 */
val KOVER_GENERATED_CLASSES = listOf(
    "*_Factory",
    "*_Factory\$*",
    "*_MembersInjector",
    "*_HiltModules*",
    "*_GeneratedInjector",
    "*_ComponentTreeDeps",
    "*_HiltComponents*",
    "Hilt_*",
    "*.Hilt_*",
    "hilt_aggregated_deps.*",
    "dagger.hilt.internal.aggregatedroot.codegen.*",
    "*_Impl",
    "*_Impl\$*",
    "*ComposableSingletons*",
    "*.BuildConfig",
)

/** Applies Kover to a module and registers its share of the merged [KOVER_VARIANT]. */
internal fun Project.configureKover(androidVariant: String?) {
    apply(plugin = "org.jetbrains.kotlinx.kover")
    extensions.configure<KoverProjectExtension> {
        currentProject {
            createVariant(KOVER_VARIANT) {
                add(androidVariant ?: "jvm")
            }
        }
        koverFilters()
        KOVER_MODULE_MIN_LINE_COVERAGE[path]?.let { floor ->
            reports.variant(KOVER_VARIANT) {
                verify {
                    rule("$path line coverage") {
                        minBound(floor)
                    }
                }
            }
        }
    }
}

internal fun KoverProjectExtension.koverFilters() {
    reports {
        filters {
            excludes {
                classes(KOVER_GENERATED_CLASSES)
                annotatedBy("androidx.compose.ui.tooling.preview.Preview")
            }
        }
    }
}
