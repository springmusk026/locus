"""Tests for tools/ci_gradle.py. Run: python3 -m unittest discover -s tools -p 'test_*.py'"""

import contextlib
import io
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import ci_gradle  # noqa: E402

BOM = "org/jetbrains/kotlin/kotlin-gradle-plugins-bom/2.4.10/kotlin-gradle-plugins-bom-2.4.10.pom"
# From unit-tests on f4a6386de (2026-12-24), shortened.
REFUSED = f"""
FAILURE: Build failed with an exception.

* Where:
Build file '/home/runner/work/locus/locus/build.gradle.kts' line: 1

* What went wrong:
Error resolving plugin [id: 'org.jetbrains.kotlinx.kover', version: '0.9.11', apply: false]
> A problem occurred configuring project ':build-logic:convention'.
             > Could not resolve org.jetbrains.kotlin:kotlin-gradle-plugins-bom:2.4.10.
                > Could not get resource 'https://plugins.gradle.org/m2/{BOM}'.
                   > Could not GET 'https://repo.maven.apache.org/maven2/{BOM}'.
                      > Received status code 429 from server: Too Many Requests
> There are 4 more failures with identical causes.

* Try:
> Run with --stacktrace option to get the stack trace.

BUILD FAILED in 2m 14s
"""
# From lint on cdc2ac19c and unit-tests on #949: Gradle names no status here.
PLUGIN = """
FAILURE: Build failed with an exception.

* What went wrong:
Plugin [id: 'dev.detekt', version: '2.0.0-alpha.6', apply: false] was not found in any of the following sources:

- Plugin Repositories (could not resolve plugin artifact 'dev.detekt:dev.detekt.gradle.plugin:2.0.0-alpha.6')
  Searched in the following repositories:
    Google

* Try:
> Run with --info or --debug option to get more log output.
"""
TESTS = """
* What went wrong:
Execution failed for task ':core:data:testDebugUnitTest'.
> There were failing tests. See the report at: file:///x/index.html

* Try:
> Run with --scan to get full insights.
"""


class RefusedTest(unittest.TestCase):
    def test_a_429_is_a_refused_download(self):
        self.assertEqual([f"https://repo.maven.apache.org/maven2/{BOM}"], ci_gradle.refused_urls(REFUSED))

    def test_a_plugin_that_could_not_be_fetched_may_be_one(self):
        path = "dev/detekt/dev.detekt.gradle.plugin/2.0.0-alpha.6/dev.detekt.gradle.plugin-2.0.0-alpha.6.pom"
        self.assertEqual(
            [f"https://repo.maven.apache.org/maven2/{path}", f"https://plugins.gradle.org/m2/{path}"],
            ci_gradle.refused_urls(PLUGIN),
        )

    def test_other_failures_are_not(self):
        missing = REFUSED.replace("429 from server: Too Many Requests", "403 from server: Forbidden")
        for output in (TESTS, missing, "", "e: file.kt:1:1 Received status code 429 from server"):
            self.assertIsNone(ci_gradle.refused_urls(output))

    def test_a_failing_test_next_to_a_refused_download_is_final(self):
        self.assertIsNone(ci_gradle.refused_urls(REFUSED + TESTS))
        self.assertIsNone(ci_gradle.refused_urls(TESTS + REFUSED))

    def test_retry_after_is_seconds_or_a_date(self):
        self.assertEqual(90, ci_gradle.retry_after("90"))
        self.assertEqual(30, ci_gradle.retry_after("Thu, 01 Jan 1970 00:01:30 GMT", now=60))
        self.assertEqual(0, ci_gradle.retry_after("Thu, 01 Jan 1970 00:00:30 GMT", now=60))
        self.assertIsNone(ci_gradle.retry_after(None))
        self.assertIsNone(ci_gradle.retry_after("soon"))


class RunTest(unittest.TestCase):
    def gradle(self, outputs, answer):
        """Runs a stand-in for Gradle that fails with each output in turn, then succeeds: (code, waits, runs)."""
        waits, asked = [], []
        with tempfile.TemporaryDirectory() as folder:
            for i, output in enumerate(outputs):
                with open(os.path.join(folder, f"{i}.txt"), "w") as file:
                    file.write(output)
            script = (
                "import os, sys\n"
                f"runs = os.path.join({folder!r}, 'runs')\n"
                "n = os.path.getsize(runs) if os.path.exists(runs) else 0\n"
                "open(runs, 'a').write('x')\n"
                f"path = os.path.join({folder!r}, f'{{n}}.txt')\n"
                "if os.path.exists(path):\n"
                "    sys.stderr.write(open(path).read())\n"
                "    sys.exit(3)\n"
            )

            def ask(url):
                asked.append(url)
                return answer

            stdout = io.TextIOWrapper(io.BytesIO(), encoding="utf-8")
            with contextlib.redirect_stdout(stdout):
                code = ci_gradle.run([sys.executable, "-c", script], sleep=waits.append, ask=ask)
            return code, waits, os.path.getsize(os.path.join(folder, "runs"))

    def test_waits_and_runs_again(self):
        self.assertEqual((0, [60, 120], 3), self.gradle([REFUSED, PLUGIN], (429, None)))

    def test_waits_as_long_as_the_server_asks(self):
        self.assertEqual((0, [200], 2), self.gradle([REFUSED], (429, 200)))

    def test_gives_up_at_once_when_the_server_asks_for_too_long(self):
        self.assertEqual((3, [], 1), self.gradle([REFUSED], (429, 86400)))

    def test_gives_up_after_four_runs(self):
        self.assertEqual((3, [60, 120, 240], 4), self.gradle([REFUSED] * 9, (429, None)))

    def test_a_plugin_that_does_not_exist_fails_at_once(self):
        self.assertEqual((3, [], 1), self.gradle([PLUGIN], (404, None)))

    def test_a_failing_test_never_runs_again(self):
        self.assertEqual((3, [], 1), self.gradle([TESTS], (429, None)))
        self.assertEqual((3, [], 1), self.gradle([REFUSED + TESTS], (429, None)))


class CacheTest(unittest.TestCase):
    def test_start_forgets_earlier_uses(self):
        with tempfile.TemporaryDirectory() as home:
            journal = os.path.join(home, "caches", "journal-1")
            os.makedirs(journal)
            open(os.path.join(journal, "file-access.bin"), "w").close()
            ci_gradle.cache_start(home, now=12)
            self.assertEqual(["file-access.properties"], os.listdir(journal))
            with open(ci_gradle.start_file(home)) as file:
                self.assertEqual("12000", file.read())

    def test_trim_keeps_downloads_and_never_fails_the_job(self):
        self.assertIn("downloadedResources.setRemoveUnusedEntriesOlderThan(0L)", ci_gradle.INIT)
        with tempfile.TemporaryDirectory() as home, contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(0, ci_gradle.cache_trim(home, "/no/gradlew"))
            ci_gradle.cache_start(home)
            self.assertEqual(0, ci_gradle.cache_trim(home, "/no/gradlew"))
        self.assertEqual(2, out.getvalue().count("::warning::"))


if __name__ == "__main__":
    unittest.main()
