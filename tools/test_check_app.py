"""Checks on the check app (`-Plocus.check=true`, dev.locus.check; docs/TESTING.md).
Run: python3 -m unittest discover -s tools -p 'test_*.py'

The check app is a debug build with its own identity, for instrumentation tests on a real phone. It
must never reach a normal build, and its identity must hang together."""

import glob
import os
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def read(path):
    with open(os.path.join(ROOT, path), encoding="utf-8") as f:
        return f.read()


def resource_names(res_dir):
    """(folder, type, name) of every value resource, and (folder, file) of every other file, under res_dir."""
    names = set()
    for path in sorted(glob.glob(os.path.join(ROOT, res_dir, "*", "*"))):
        folder = os.path.basename(os.path.dirname(path))
        if folder.startswith("values"):
            for item in ET.parse(path).getroot():
                kind = item.get("type", item.tag) if item.tag == "item" else item.tag
                names.add((folder, kind, item.get("name")))
        else:
            names.add((folder, os.path.splitext(os.path.basename(path))[0]))
    return names


class CheckAppTest(unittest.TestCase):
    def test_no_normal_build_passes_the_flag(self):
        # Without the flag the debug build is Locus Debug and release is Locus, so a build that never
        # names it can't produce the check app.
        files = [".github/workflows/ci.yml", ".github/workflows/release.yml", "gradle.properties"]
        files += sorted(os.path.relpath(p, ROOT) for p in glob.glob(os.path.join(ROOT, "docs/fdroid/**/*"), recursive=True) if os.path.isfile(p))
        for path in files:
            with self.subTest(path=path):
                self.assertNotIn("locus.check", read(path))

    def test_no_workflow_uploads_or_publishes_it(self):
        # A workflow can only upload or publish the check app if it builds it (the flag) or names its
        # package. None does, so none ships it, on a pull request or a release.
        for path in sorted(glob.glob(os.path.join(ROOT, ".github/workflows/*.y*ml"))):
            text = open(path, encoding="utf-8").read()
            for needle in ("locus.check", "dev.locus.check", "Locus Check"):
                with self.subTest(workflow=os.path.basename(path), needle=needle):
                    self.assertNotIn(needle, text)

    def test_return_scheme_matches_the_sign_in_redirect(self):
        gradle = read("app/build.gradle.kts")
        kotlin = read("core/data/src/main/kotlin/dev/locus/core/data/auth/LoopbackRedirect.kt")
        built = re.search(r'manifestPlaceholders\["returnScheme"\] = if \(checkApp\) "([^"]+)"', gradle)
        self.assertIsNotNone(built, "app/build.gradle.kts no longer sets the check app's returnScheme")
        self.assertIn('applicationIdSuffix = suffix', gradle)
        self.assertIn('if (checkApp) ".check"', gradle)
        returned = re.search(r'endsWith\("\.check"\) -> "([^"]+)://signed-in"', kotlin)
        self.assertIsNotNone(returned, "LoopbackRedirect.returnUri no longer handles .check")
        self.assertEqual(built.group(1), returned.group(1))
        self.assertNotIn(built.group(1), ("locus", "locus-debug"))

    def test_check_res_defines_what_debug_res_does(self):
        # src/check/res replaces src/debug/res in the check app, so a name only debug defines would be lost.
        debug = resource_names("app/src/debug/res")
        check = resource_names("app/src/check/res")
        self.assertTrue(debug)
        self.assertEqual(debug, check)


if __name__ == "__main__":
    unittest.main()
