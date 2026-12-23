"""Tests for tools/check_tests_ran.py. Run: python3 -m unittest discover -s tools -p 'test_*.py'"""

import contextlib
import io
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import check_tests_ran  # noqa: E402

LOGIC = """package dev.locus

import org.junit.Test

class LogicTest {
    @Test
    fun one() = Unit

    @Test(expected = IllegalStateException::class)
    fun two() = Unit

    // @TestInstance and a comment naming @Test aren't tests.
}
"""
SHOTS = """package dev.locus

@RunWith(AndroidJUnit4::class)
class RowScreenshots : ScreenshotTest() {
    @Test fun row() = Unit
}
"""


def report(cls, tests, skipped=0):
    cases = "".join(
        f'<testcase name="t{i}" classname="{cls}">{"<skipped/>" if i < skipped else ""}</testcase>' for i in range(tests)
    )
    return f'<testsuite name="{cls}" tests="{tests}">{cases}</testsuite>'


class CheckTestsRanTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

    def write(self, path, text):
        full = os.path.join(self.tmp.name, path)
        os.makedirs(os.path.dirname(full), exist_ok=True)
        with open(full, "w", encoding="utf-8") as f:
            f.write(text)

    def run_main(self, *args):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = check_tests_ran.main([*args, "--root", self.tmp.name])
        return code, out.getvalue()

    def unit(self, cls, tests, skipped=0, module="core/a", task="testDebugUnitTest"):
        self.write(f"{module}/build/test-results/{task}/TEST-{cls}.xml", report(cls, tests, skipped))

    def device(self, cls, tests, skipped=0):
        self.write("app/build/outputs/androidTest-results/connected/debug/TEST-avd.xml", report(cls, tests, skipped))

    def test_passes_when_every_test_ran(self):
        self.write("core/a/src/test/kotlin/LogicTest.kt", LOGIC)
        self.unit("dev.locus.LogicTest", 2)
        code, out = self.run_main("unit")
        self.assertEqual(code, 0, out)
        self.assertIn("2 tests ran", out)

    def test_reads_a_plain_kotlin_modules_reports(self):
        self.write("core/a/src/test/kotlin/LogicTest.kt", LOGIC)
        self.unit("dev.locus.LogicTest", 2, task="test")
        self.assertEqual(self.run_main("unit")[0], 0)

    def test_fails_without_a_report(self):
        self.write("core/a/src/test/kotlin/LogicTest.kt", LOGIC)
        code, out = self.run_main("unit")
        self.assertEqual(code, 1)
        self.assertIn("LogicTest has 2 tests in the source, 0 in the report", out)

    def test_fails_when_one_module_of_two_ran_nothing(self):
        self.write("core/a/src/test/kotlin/LogicTest.kt", LOGIC)
        self.write("core/b/src/test/kotlin/LogicTest.kt", LOGIC)
        self.unit("dev.locus.LogicTest", 2)
        code, out = self.run_main("unit")
        self.assertEqual(code, 1)
        self.assertIn("core/b: no test ran", out)

    def test_fails_when_fewer_ran_than_written(self):
        self.write("core/a/src/test/kotlin/LogicTest.kt", LOGIC)
        self.unit("dev.locus.LogicTest", 1)
        self.assertEqual(self.run_main("unit")[0], 1)

    def test_fails_when_every_test_was_skipped(self):
        self.write("core/a/src/test/kotlin/LogicTest.kt", LOGIC)
        self.unit("dev.locus.LogicTest", 2, skipped=2)
        self.assertEqual(self.run_main("unit")[0], 1)

    def test_fails_when_there_is_nothing_to_check(self):
        self.assertEqual(self.run_main("unit")[0], 1)
        self.assertEqual(self.run_main("device")[0], 1)
        self.assertEqual(self.run_main("unit", "--module", "store/play")[0], 1)

    def test_screenshots_need_only_the_screenshot_classes(self):
        self.write("core/a/src/test/kotlin/LogicTest.kt", LOGIC)
        self.write("core/a/src/test/kotlin/RowScreenshots.kt", SHOTS)
        self.assertEqual(self.run_main("screenshots")[0], 1)
        self.unit("dev.locus.RowScreenshots", 1)
        self.assertEqual(self.run_main("screenshots")[0], 0)
        self.assertEqual(self.run_main("unit")[0], 1)

    def test_the_play_module_is_checked_only_when_named(self):
        self.write("core/a/src/test/kotlin/LogicTest.kt", LOGIC)
        self.unit("dev.locus.LogicTest", 2)
        self.write("store/play/src/test/kotlin/LogicTest.kt", LOGIC)
        self.assertEqual(self.run_main("unit")[0], 0)
        self.assertEqual(self.run_main("unit", "--module", "store/play")[0], 1)

    def test_an_empty_device_report_fails(self):
        self.write("app/src/androidTest/kotlin/LogicTest.kt", LOGIC)
        self.write("app/build/outputs/androidTest-results/connected/debug/TEST-avd.xml", '<testsuite tests="0"/>')
        code, out = self.run_main("device")
        self.assertEqual(code, 1)
        self.assertIn("app: no test ran", out)

    def test_a_device_test_may_not_be_skipped_unless_listed(self):
        self.write("app/src/androidTest/kotlin/LogicTest.kt", LOGIC)
        self.device("dev.locus.LogicTest", 2, skipped=1)
        self.assertEqual(self.run_main("device")[0], 1)
        self.device("dev.locus.LogicTest", 2)
        self.assertEqual(self.run_main("device")[0], 0)

    def test_counts_java_tests(self):
        self.write("core/a/src/test/java/dev/OldTest.java", """package dev;
public class OldTest extends TestCase {
    @Test
    public void one() {}
}
""")
        self.assertEqual(self.run_main("unit")[0], 1)
        self.unit("dev.OldTest", 1)
        self.assertEqual(self.run_main("unit")[0], 0)

    def test_counts_the_tests_a_class_inherits(self):
        self.write("core/a/src/test/kotlin/Base.kt", "package dev\n\nabstract class Base {\n    @Test fun a() = Unit\n}\n")
        self.write("core/a/src/test/kotlin/RealTest.kt", "package dev\n\nclass RealTest : Base()\n")
        code, out = self.run_main("unit")
        self.assertEqual(code, 1)
        self.assertIn("dev.RealTest has 1 tests in the source, 0 in the report", out)
        self.unit("dev.RealTest", 1)
        self.assertEqual(self.run_main("unit")[0], 0)

    def test_a_type_between_two_test_classes_keeps_their_counts_apart(self):
        second = LOGIC.replace("package dev.locus", "").replace("LogicTest", "OtherTest")
        self.write("core/a/src/test/kotlin/LogicTest.kt", LOGIC + "\ndata class Row(val a: Int)\n\nprivate object Fixture\n" + second)
        self.unit("dev.locus.LogicTest", 2)
        self.unit("dev.locus.OtherTest", 2)
        code, out = self.run_main("unit")
        self.assertEqual(code, 0, out)

    def test_the_listed_device_classes_exist(self):
        root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        found = check_tests_ran.source_tests(os.path.join(root, "app"), "androidTest")
        self.assertLessEqual(set(check_tests_ran.DEVICE_SKIPS), set(found))


if __name__ == "__main__":
    unittest.main()
