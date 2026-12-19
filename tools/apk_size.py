#!/usr/bin/env python3
"""Print what takes the space in an APK, and optionally fail when the APK file is too big.

Locus ships large native libraries (llama.cpp and the ggml CPU variants), so the APK size is worth
watching. The release workflow runs this on the APK it already built, and `--max-mib` turns the
size into a gate (docs/RELEASING.md, "APK size"). It is also handy locally to see where a size
change came from.

The app sets useLegacyPackaging = true (proot needs the libraries extracted to disk), so the native
libraries are stored compressed in the APK. The "compressed" column is therefore what users
download; "uncompressed" is what they take on disk once installed.

For each APK it prints the file size, a table by group (entry count, compressed bytes, uncompressed
bytes, % of the APK file size, by compressed bytes), the ggml CPU variants one per line, and the K
largest entries by compressed size.

Usage: tools/apk_size.py [--max-mib N] [--top K] APK...
  --max-mib N  exit 1 (with an ::error:: line) if any APK file is above N MiB (1 MiB = 1,048,576 bytes)
  --top K      how many of the largest entries to list (default 15)
Exit codes: 0 ok, 1 over the limit, 2 an APK can't be read. Standard library only.
"""
import argparse
import os
import sys
import zipfile

MIB = 1024 * 1024

GROUPS = (
    "native: ggml CPU variants",
    "native: llama.cpp",
    "native: other",
    "dex",
    "resources",
    "assets",
    "other",
)
LLAMA_LIBS = {"libllama.so", "liblocusllama.so", "libggml.so", "libggml-base.so", "libc++_shared.so"}


def group_of(name):
    """Group of a zip entry name; the first match wins."""
    if name.startswith("lib/"):
        base = name.rsplit("/", 1)[-1]
        if base.startswith("libggml-cpu") and base.endswith(".so"):
            return GROUPS[0]
        if base in LLAMA_LIBS:
            return GROUPS[1]
        return GROUPS[2]
    if "/" not in name and name.startswith("classes") and name.endswith(".dex"):
        return GROUPS[3]
    if name.startswith("res/") or name == "resources.arsc":
        return GROUPS[4]
    if name.startswith("assets/"):
        return GROUPS[5]
    return GROUPS[6]


def breakdown(path):
    """Return {"file_size", "groups": {group: {count, compressed, uncompressed}}, "entries": [(name, comp, uncomp)]}."""
    groups = {g: {"count": 0, "compressed": 0, "uncompressed": 0} for g in GROUPS}
    entries = []
    with zipfile.ZipFile(path) as z:
        for info in z.infolist():
            if info.is_dir():
                continue
            g = groups[group_of(info.filename)]
            g["count"] += 1
            g["compressed"] += info.compress_size
            g["uncompressed"] += info.file_size
            entries.append((info.filename, info.compress_size, info.file_size))
    return {"file_size": os.path.getsize(path), "groups": groups, "entries": entries}


def report(path, info, top):
    size = info["file_size"]
    print(f"{path}: {size:,} bytes ({size / MIB:.2f} MiB)")
    print()
    rows = [(g, d["count"], d["compressed"], d["uncompressed"]) for g, d in info["groups"].items()]
    w = max(len(r[0]) for r in rows)
    print(f"{'group':<{w}}  {'entries':>8}  {'compressed':>14}  {'uncompressed':>14}  {'% of APK':>8}")
    for g, count, comp, uncomp in rows:
        pct = 100.0 * comp / size if size else 0.0
        print(f"{g:<{w}}  {count:>8,}  {comp:>14,}  {uncomp:>14,}  {pct:>7.1f}%")
    variants = sorted(e for e in info["entries"] if group_of(e[0]) == GROUPS[0])
    for name, comp, _ in variants:
        print(f"  {name}  {comp:,}")
    print()
    print(f"Largest {top} entries by compressed size:")
    largest = sorted(info["entries"], key=lambda e: (-e[1], e[0]))[:top]
    if largest:
        nw = max(len(e[0]) for e in largest)
        print(f"{'entry':<{nw}}  {'compressed':>14}  {'uncompressed':>14}")
        for name, comp, uncomp in largest:
            print(f"{name:<{nw}}  {comp:>14,}  {uncomp:>14,}")
    print()


def main(argv):
    p = argparse.ArgumentParser(description="Show what takes the space in an APK.")
    p.add_argument("--max-mib", type=float, default=None, help="fail if an APK file is above this many MiB")
    p.add_argument("--top", type=int, default=15, help="number of largest entries to list (default 15)")
    p.add_argument("apks", nargs="+", metavar="APK")
    args = p.parse_args(argv)
    if args.max_mib is not None and not args.max_mib > 0:  # also rejects nan
        p.error("--max-mib must be a positive number")
    if args.top < 0:
        p.error("--top must be 0 or more")

    over = []
    for path in args.apks:
        try:
            info = breakdown(path)
        except Exception as e:  # noqa: BLE001 - OSError, BadZipFile, or zipfile's NotImplementedError
            print(f"::error::apk_size: cannot read {path}: {e}")
            return 2
        report(path, info, args.top)
        if args.max_mib is not None and info["file_size"] > args.max_mib * MIB:
            over.append((path, info["file_size"]))

    for path, size in over:
        print(f'::error::{path} is {size / MIB:.2f} MiB, above the {args.max_mib:g} MiB limit '
              f'(docs/RELEASING.md, "APK size").')
    return 1 if over else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
