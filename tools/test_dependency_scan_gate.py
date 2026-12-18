"""Tests for tools/dependency_scan_gate.py. Run: python3 -m unittest discover -s tools -p 'test_*.py'"""

import io
import json
import os
import sys
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import dependency_scan_gate as gate  # noqa: E402


def kts(*lines, name="feature/chat/build.gradle.kts"):
    return {"filename": name, "patch": "@@ -1,3 +1,3 @@\n dependencies {\n" + "\n".join(lines) + "\n }"}


class DependencyScanGateTest(unittest.TestCase):
    def scan(self, *files):
        return gate.decide(list(files))[0]

    def test_a_test_dependency_line_skips_the_scan(self):
        self.assertFalse(self.scan(kts("+    testImplementation(libs.turbine)")))
        self.assertFalse(self.scan(kts("-    androidTestImplementation(libs.androidx.test.runner)")))
        self.assertFalse(self.scan(kts("+    testImplementation(projects.core.testing)")))
        self.assertFalse(self.scan(kts('+    "testImplementation"(project(":core:screenshot"))')))
        self.assertFalse(self.scan(kts("+    debugImplementation(libs.androidx.compose.ui.tooling)")))
        self.assertFalse(self.scan(kts("+    kspTest(libs.hilt.compiler)")))

    def test_a_comment_or_blank_line_skips_the_scan(self):
        self.assertFalse(self.scan(kts("+    // implementation(libs.foo)", "+")))

    def test_anything_not_plainly_test_only_scans(self):
        # A multi-line declaration's argument, add(), resolution rules, options, variant selection, settings.
        self.assertTrue(self.scan(kts("+        libs.okhttp")))
        self.assertTrue(self.scan(kts('+    add("implementation", libs.x)')))
        self.assertTrue(self.scan(kts('+    resolutionStrategy.force("a:b:1")')))
        self.assertTrue(self.scan(kts('+        version { strictly("1.0") }')))
        self.assertTrue(self.scan(kts("+        isTransitive = false")))
        self.assertTrue(self.scan(kts('+    missingDimensionStrategy("store", "github")')))
        self.assertTrue(self.scan(kts('+    namespace = "dev.locus.feature.chat"')))

    def test_unusable_input_scans(self):
        self.assertTrue(self.scan())
        self.assertTrue(gate.decide([{"filename": "x.kt"}] * 3000)[0])
        out = io.StringIO()
        with mock.patch("sys.stdin", io.StringIO('{"message": "API rate limit exceeded"}')), mock.patch("sys.stdout", out):
            gate.main()
        self.assertTrue(out.getvalue().startswith("scan=true"), out.getvalue())

    def test_a_shipped_dependency_scans(self):
        self.assertTrue(self.scan(kts("+    implementation(libs.okhttp)")))
        self.assertTrue(self.scan(kts("-    api(projects.core.agent)")))
        self.assertTrue(self.scan(kts('+    "implementation"(libs.lib("room3.runtime"))')))
        self.assertTrue(self.scan(kts("+    runtimeOnly(libs.slf4j)")))
        self.assertTrue(self.scan(kts("+    playImplementation(libs.play.app.update)")))
        self.assertTrue(self.scan(kts("+    implementation(platform(libs.compose.bom))")))

    def test_plugins_modules_and_resolution_rules_scan(self):
        self.assertTrue(self.scan(kts("+    alias(libs.plugins.hilt)")))
        self.assertTrue(self.scan(kts('+include(":core:new")', name="settings.gradle.kts")))
        self.assertTrue(self.scan(kts('+        substitute(module("a:b")).using(module("a:c:1"))')))
        self.assertTrue(self.scan(kts('+    exclude(group = "com.google")')))

    def test_files_the_scan_reads_always_scan(self):
        self.assertTrue(self.scan({"filename": "gradle/verification-metadata.xml", "patch": "+x"}))
        self.assertTrue(self.scan({"filename": "gradle/libs.versions.toml"}))
        self.assertTrue(self.scan({"filename": "build-logic/convention/src/main/kotlin/X.kt"}))
        self.assertTrue(self.scan({"filename": "gradle.properties"}))

    def test_a_build_file_without_a_patch_scans(self):
        self.assertTrue(self.scan({"filename": "app/build.gradle.kts"}))

    def test_other_files_are_ignored(self):
        self.assertFalse(self.scan({"filename": "feature/chat/src/main/kotlin/A.kt", "patch": "+implementation(x)"}))

    def test_paginated_input_and_output(self):
        pages = json.dumps([kts("+    testImplementation(libs.a)")]) + "\n" + json.dumps([kts("+    implementation(libs.b)")])
        out = io.StringIO()
        with mock.patch("sys.stdin", io.StringIO(pages)), mock.patch("sys.stdout", out):
            self.assertEqual(0, gate.main())
        self.assertTrue(out.getvalue().startswith("scan=true\nreason="), out.getvalue())


if __name__ == "__main__":
    unittest.main()
