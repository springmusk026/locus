"""Tests for tools/check_page_size.py. Run: python3 -m unittest discover -s tools -p 'test_*.py'"""

import contextlib
import io
import json
import os
import struct
import sys
import tempfile
import unittest
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import check_page_size  # noqa: E402

LOAD, RELRO, NOTE = 1, 0x6474E552, 4
R, RW, RX = 4, 6, 5
K4, K16 = 0x1000, 0x4000
ARM, INTEL = "lib/arm64-v8a/", "lib/x86_64/"


def elf(*segments):
    """A 64-bit ELF file with only a header and these (type, flags, vaddr, memsz, align) segments."""
    ident = b"\x7fELF\x02\x01\x01" + bytes(9)
    header = ident + struct.pack("<HHIQQQIHHHHHH", 3, 183, 1, 0, 64, 0, 0, 64, 56, len(segments), 0, 0, 0)
    return header + b"".join(struct.pack("<IIQQQQQQ", kind, flags, 0, vaddr, vaddr, memsz, memsz, align)
                             for kind, flags, vaddr, memsz, align in segments)


GOOD = elf((LOAD, RX, 0, 0x5000, K16), (LOAD, RW, 0x9000, 0x3000, K16), (RELRO, R, 0x9000, 0x3000, 1))
OLD = elf((LOAD, RX, 0, 0x5000, K4), (LOAD, RW, 0x6000, 0x1000, K4))


def message(number, body):
    return bytes([number << 3 | 2, len(body)]) + body


def config(alignment=None):
    """A BundleConfig.pb: bundletool's version, then the native library settings (enabled, alignment)."""
    native = b"\x08\x01" + (b"" if alignment is None else bytes([2 << 3, alignment]))
    return message(1, message(2, b"1.18.3")) + message(2, message(1, b"") + message(2, native))


class CheckPageSizeTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

    def archive(self, entries, name="app.apk", compression=zipfile.ZIP_DEFLATED):
        path = os.path.join(self.tmp.name, name)
        with zipfile.ZipFile(path, "w", compression) as z:
            for entry, data in entries.items():
                z.writestr(entry, data)
        return path

    def run_main(self, *args):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = check_page_size.main(list(args))
        return code, out.getvalue()

    def test_aligned_libraries_pass_and_each_is_named(self):
        code, out = self.run_main(self.archive({ARM + "liba.so": GOOD, INTEL + "libb.so": GOOD, "classes.dex": b"dex"}))
        self.assertEqual(code, 0, out)
        self.assertIn(f"ok    {ARM}liba.so: LOAD 2**14 2**14", out)
        self.assertIn(f"ok    {INTEL}libb.so: LOAD 2**14 2**14", out)
        self.assertIn("2 64-bit native libraries checked, 0 problem(s).", out)

    def test_more_than_16_kb_passes(self):
        self.assertEqual(check_page_size.check_elf(elf((LOAD, RX, 0, 0x5000, 0x10000))), ("2**16", []))

    def test_one_segment_at_4_kb_fails_in_either_abi(self):
        mixed = elf((LOAD, RX, 0, 0x5000, K16), (LOAD, RW, 0x9000, 0x1000, K4))
        for abi in (ARM, INTEL):
            code, out = self.run_main(self.archive({abi + "libgood.so": GOOD, abi + "libmixed.so": mixed}))
            self.assertEqual(code, 1)
            self.assertIn(f"FAIL  {abi}libmixed.so: LOAD 2**14 2**12; LOAD aligned to 2**12, needs 2**14 or more", out)
            self.assertIn(f"ok    {abi}libgood.so", out)

    def test_other_segments_may_have_any_alignment(self):
        self.assertEqual(check_page_size.check_elf(elf((LOAD, RX, 0, 0x5000, K16), (NOTE, R, 0x200, 0x20, 4)))[1], [])

    def test_32_bit_libraries_are_skipped_by_name(self):
        code, out = self.run_main(self.archive({"lib/armeabi-v7a/liba.so": b"32-bit", ARM + "liba.so": GOOD}))
        self.assertEqual(code, 0, out)
        self.assertIn("skip  lib/armeabi-v7a/liba.so", out)

    def test_no_64_bit_library_fails(self):
        for entries in ({"classes.dex": b"dex"}, {"lib/x86/liba.so": GOOD}, {"assets/lib/arm64-v8a/liba.so": GOOD}):
            code, out = self.run_main(self.archive(entries))
            self.assertEqual(code, 1, entries)
            self.assertIn("nothing was checked", out)

    def test_one_empty_archive_fails_the_run(self):
        full, empty = self.archive({ARM + "liba.so": GOOD}), self.archive({"a": b"a"}, "empty.apk")
        self.assertEqual(self.run_main(full, empty)[0], 1)
        self.assertEqual(self.run_main(empty, full)[0], 1)

    def test_a_library_that_is_not_a_whole_64_bit_elf_file_fails(self):
        no_load = elf((NOTE, R, 0, 4, 4))
        cases = {"not an ELF": b"#!/bin/sh\n", "64-bit": b"\x7fELF\x01\x01" + bytes(60), "cut-off": GOOD[:80], "no LOAD": no_load}
        for expected, data in cases.items():
            code, out = self.run_main(self.archive({ARM + "libx.so": data}))
            self.assertEqual(code, 1, expected)
            self.assertIn(expected, out)

    def test_relro_examples_from_androids_page(self):
        def problems(load, relro):
            return check_page_size.check_elf(elf((LOAD, RX, 0, 0x100, K16), (LOAD, RW, *load, K16), (RELRO, R, *relro, 1)))[1]
        # Example 1: ends at 0xe1000 with data after it.
        self.assertEqual(problems((0xDFAF0, 0x4510), (0xDFAF0, 0x1510)),
                         ["RELRO ends at 0xe1000, not on a 16 KB boundary, and writable data follows it"])
        self.assertEqual(problems((0xDFAF0, 0x3510), (0xDFAF0, 0x510)), [])  # Example 2: ends on a boundary.
        self.assertEqual(problems((0x4680, 0x980), (0x4680, 0x980)), [])  # Example 4: fills its LOAD segment.

    def test_uncompressed_library_must_start_on_a_16_kb_boundary(self):
        code, out = self.run_main(self.archive({ARM + "liba.so": GOOD}, compression=zipfile.ZIP_STORED))
        self.assertEqual(code, 1)
        self.assertIn("stored uncompressed, but not on a 16 KB boundary", out)

        path, name = os.path.join(self.tmp.name, "aligned.apk"), ARM + "liba.so"
        with zipfile.ZipFile(path, "w") as z:
            info = zipfile.ZipInfo(name)
            padding = K16 - 30 - len(name)
            info.extra = struct.pack("<HH", 0xD935, padding - 4) + bytes(padding - 4)  # as zipalign pads
            z.writestr(info, GOOD)
        self.assertEqual(self.run_main(path)[0], 0)

    def bundle(self, pb, library=GOOD):
        return self.archive({"base/lib/arm64-v8a/liba.so": library, "BundleConfig.pb": pb}, "app.aab")

    def test_bundle_asking_for_16_kb_passes(self):
        code, out = self.run_main(self.bundle(config(2)))
        self.assertEqual(code, 0, out)
        self.assertIn("ok    BundleConfig.pb: PAGE_ALIGNMENT_16K", out)
        self.assertIn("ok    base/lib/arm64-v8a/liba.so", out)

    def test_bundle_asking_for_4_kb_or_nothing_fails(self):
        for pb, said in ((config(1), "4K"), (config(), "UNSPECIFIED"), (b"", "UNSPECIFIED")):
            code, out = self.run_main(self.bundle(pb))
            self.assertEqual(code, 1, said)
            self.assertIn(f"FAIL  BundleConfig.pb: PAGE_ALIGNMENT_{said}, needs PAGE_ALIGNMENT_16K", out)

    def test_bundle_with_the_setting_but_an_old_library_fails(self):
        code, out = self.run_main(self.bundle(config(2), OLD))
        self.assertEqual(code, 1)
        self.assertIn("FAIL  base/lib/arm64-v8a/liba.so", out)

    def test_unreadable_archives_and_no_arguments(self):
        broken = os.path.join(self.tmp.name, "broken.apk")
        with open(broken, "wb") as f:
            f.write(b"not a zip")
        for path in (broken, os.path.join(self.tmp.name, "missing.apk"), self.bundle(b"\x12\x7f")):
            code, out = self.run_main(path)
            self.assertEqual(code, 2, path)
            self.assertIn("::error::check_page_size: cannot read", out)
        self.assertEqual(self.run_main()[0], 2)

    def test_the_checks_run_it_on_what_they_build(self):
        with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "prerelease_checks.json"), encoding="utf-8") as f:
            checks = {c["id"]: c for c in json.load(f)["checks"]}
        for cid, key in (("release-build", "apks"), ("play-build", "proof")):
            self.assertIn(["python3", "tools/check_page_size.py", *checks[cid][key]], checks[cid]["run"])


if __name__ == "__main__":
    unittest.main()
