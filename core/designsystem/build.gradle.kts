plugins {
    alias(libs.plugins.locus.android.library)
    alias(libs.plugins.locus.android.compose)
    alias(libs.plugins.locus.android.screenshots)
}

android {
    namespace = "dev.locus.core.designsystem"
}

dependencies {
    // Plain data only: the task budget editor shows a TaskBudget.
    implementation(projects.core.model)
    implementation(libs.androidx.activity.compose)
}

// DesignGuardTest scans the other modules' sources (docs/design/design-system.md, "Guardrail"), so
// they are inputs of this module's tests: a cached result must not hide a new raw colour elsewhere.
val designGuardRoot: File = rootDir
tasks.withType<Test>().configureEach {
    inputs.files(
        fileTree(designGuardRoot) {
            include("app/src/main/**/*.kt", "core/*/src/main/**/*.kt", "feature/*/src/main/**/*.kt")
            exclude("core/designsystem/**")
        },
    ).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("designGuardSources")
    inputs.file(layout.projectDirectory.file("design-guard-baseline.txt"))
        .withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("designGuardBaseline")
    // HardcodedTextGuardTest (docs/design/localization.md) also counts this module's own text.
    inputs.files(
        fileTree(designGuardRoot) { include("core/designsystem/src/main/**/*.kt") },
    ).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("hardcodedTextOwnSources")
    inputs.file(layout.projectDirectory.file("hardcoded-text-baseline.properties"))
        .withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("hardcodedTextBaseline")
    // ModuleBorderTest reads every module's build file, the convention plugins and the Play module's code.
    inputs.files(
        fileTree(designGuardRoot) {
            include("*/build.gradle.kts", "*/*/build.gradle.kts", "build-logic/convention/src/main/kotlin/**/*.kt", "store/*/src/main/**/*.kt")
        },
    ).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("moduleBorderSources")
    inputs.file(layout.projectDirectory.file("module-borders.txt"))
        .withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("moduleBorders")
}
