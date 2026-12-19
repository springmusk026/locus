"""Tests for tools/apk_size.py. Run: python3 -m unittest discover -s tools -p 'test_*.py'"""

import contextlib
import io
import os
import sys
import tempfile
import unittest
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import apk_size  # noqa: E402

ABI = "lib/arm64-v8a/"
ENTRIES = {
    ABI + "libggml-cpu-android_armv8.0_1.so": b"c" * 3000,
    ABI + "libllama.so": b"l" * 5000,
    ABI + "libproot.so": b"p" * 1000,
    "classes.dex": b"d" * 2000,
    "classes2.dex": b"e" * 1500,
    "res/x.xml": b"<x/>" * 100,
    "resources.arsc": b"r" * 800,
    "assets/a.bin": bytes(range(256)) * 4,
    "META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\n",
}


class ApkSizeTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.apk = os.path.join(self.tmp.name, "app.apk")
        with zipfile.ZipFile(self.apk, "w", zipfile.ZIP_DEFLATED) as z:
            for name, data in ENTRIES.items():
                z.writestr(name, data)

    def tearDown(self):
        self.tmp.cleanup()

    def run_main(self, *args):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = apk_size.main(list(args))
        return code, out.getvalue()

    def test_group_of(self):
        cases = {
            "lib/arm64-v8a/libggml-cpu-android_armv8.0_1.so": "native: ggml CPU variants",
            "lib/x86_64/libggml-cpu.so": "native: ggml CPU variants",
            "lib/arm64-v8a/libllama.so": "native: llama.cpp",
            "lib/arm64-v8a/libggml-base.so": "native: llama.cpp",
            "lib/arm64-v8a/libggml.so": "native: llama.cpp",
            "lib/arm64-v8a/liblocusllama.so": "native: llama.cpp",
            "lib/arm64-v8a/libc++_shared.so": "native: llama.cpp",
            "lib/arm64-v8a/libproot.so": "native: other",
            "classes.dex": "dex",
            "classes2.dex": "dex",
            "res/x.xml": "resources",
            "resources.arsc": "resources",
            "assets/a.bin": "assets",
            "META-INF/MANIFEST.MF": "other",
            "AndroidManifest.xml": "other",
            "kotlin/kotlin.kotlin_builtins": "other",
            "assets/classes.dex": "assets",
        }
        for name, group in cases.items():
            self.assertEqual(apk_size.group_of(name), group, name)

    def test_breakdown_totals(self):
        info = apk_size.breakdown(self.apk)
        groups = info["groups"]
        with zipfile.ZipFile(self.apk) as z:
            infos = z.infolist()
        self.assertEqual(sum(g["count"] for g in groups.values()), len(infos))
        self.assertEqual(sum(g["compressed"] for g in groups.values()), sum(i.compress_size for i in infos))
        self.assertEqual(sum(g["uncompressed"] for g in groups.values()), sum(len(d) for d in ENTRIES.values()))
        self.assertEqual(info["file_size"], os.path.getsize(self.apk))
        self.assertEqual(groups["dex"]["count"], 2)
        self.assertEqual(groups["native: ggml CPU variants"]["count"], 1)
        self.assertEqual(groups["native: llama.cpp"]["uncompressed"], 5000)
        self.assertEqual(groups["native: other"]["uncompressed"], 1000)

    def test_report_lists_variants_and_top(self):
        code, out = self.run_main("--top", "2", self.apk)
        self.assertEqual(code, 0)
        self.assertIn("MiB)", out)
        self.assertIn("  " + ABI + "libggml-cpu-android_armv8.0_1.so", out)
        self.assertIn("Largest 2 entries", out)

    def test_no_limit_returns_zero(self):
        code, out = self.run_main(self.apk)
        self.assertEqual(code, 0)
        self.assertNotIn("::error::", out)

    def test_under_limit_returns_zero(self):
        code, out = self.run_main("--max-mib", "10", self.apk)
        self.assertEqual(code, 0)
        self.assertNotIn("::error::", out)

    def test_over_limit_returns_one_with_error_line(self):
        code, out = self.run_main("--max-mib", "0.0001", self.apk)
        self.assertEqual(code, 1)
        errors = [l for l in out.splitlines() if l.startswith("::error::")]
        self.assertEqual(len(errors), 1)
        self.assertIn(self.apk + " is ", errors[0])
        self.assertIn('MiB limit (docs/RELEASING.md, "APK size").', errors[0])

    def test_missing_file_returns_two(self):
        code, out = self.run_main(os.path.join(self.tmp.name, "nope.apk"))
        self.assertEqual(code, 2)
        self.assertIn("nope.apk", out)


if __name__ == "__main__":
    unittest.main()
