#!/usr/bin/env python3
"""Check that an APK or app bundle has no Google Play or Google Play services code.

The GitHub and F-Droid builds must not carry the Play in-app update library (only the Play build,
`-Plocus.store=play`, includes `:store:play`; docs/design/updates.md, "Play build"). F-Droid's scanner
flags `com/google/android/gms` and `com/google/android/play` in an APK's dex (docs/FDROID.md), so CI runs
this on the release APK it already builds.

It reads every classes*.dex in the archive (an APK's root, or a bundle's base/dex/) and looks for the
type descriptors `Lcom/google/android/play/` and `Lcom/google/android/gms/` in the dex string data, and
for the packages' names in the manifest (the `com.google.android.gms.version` meta-data and Play's
dialog activity). R8 can rename classes, but these libraries keep their names (their keep rules and
the manifest entries refer to them), and a match anywhere fails the check.

Usage: tools/check_no_play_services.py [--expect-present] ARCHIVE...
  --expect-present  invert: fail unless they are there (to check the Play bundle, which proves the
                    check sees what it looks for). Standard library only.
"""
import sys
import zipfile

DEX_MARKERS = (b"Lcom/google/android/play/", b"Lcom/google/android/gms/")
MANIFEST_NAMES = ("com.google.android.play", "com.google.android.gms")


def manifest_hits(data):
    """Names in a binary manifest: UTF-16 in an APK's binary XML, UTF-8 in a bundle's protobuf."""
    hits = set()
    for name in MANIFEST_NAMES:
        if name.encode("utf-8") in data or name.encode("utf-16-le") in data:
            hits.add(name)
    return hits


def scan(path):
    hits = set()
    with zipfile.ZipFile(path) as z:
        names = z.namelist()
        dexes = [n for n in names if n.rsplit("/", 1)[-1].startswith("classes") and n.endswith(".dex")]
        if not dexes:
            raise SystemExit(f"{path}: no classes*.dex inside; is this an APK or an app bundle?")
        for n in dexes:
            data = z.read(n)
            for marker in DEX_MARKERS:
                if marker in data:
                    hits.add(f"{n}: {marker.decode()[1:].rstrip('/').replace('/', '.')}")
        for n in names:
            if n.endswith("AndroidManifest.xml"):
                hits.update(f"{n}: {h}" for h in manifest_hits(z.read(n)))
    return sorted(hits)


def main(argv):
    expect = "--expect-present" in argv
    paths = [a for a in argv if a != "--expect-present"]
    if not paths:
        print(__doc__)
        return 2
    failed = False
    for path in paths:
        hits = scan(path)
        if expect and not hits:
            print(f"FAIL {path}: expected Play classes, found none")
            failed = True
        elif not expect and hits:
            print(f"FAIL {path}: Google Play code in a build that must not have it:")
            for h in hits:
                print(f"  {h}")
            failed = True
        else:
            print(f"ok   {path}" + (f" ({len(hits)} Play references)" if expect else ": no com.google.android.play or com.google.android.gms"))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
