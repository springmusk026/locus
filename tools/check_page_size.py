#!/usr/bin/env python3
"""Check that an APK or app bundle is ready for devices with 16 KB memory pages.

From 2027-02-01 Google Play refuses updates that aren't. The rules are Android's
(https://developer.android.com/guide/practices/page-sizes, read 2026-12-25). For every native library of a
64-bit ABI (arm64-v8a, x86_64), including the programs Locus ships as lib*.so:

  LOAD   every LOAD segment is aligned to at least 16 KB (2**14).
  RELRO  the read-only-after-start part (GNU_RELRO) ends on a 16 KB boundary, or nothing writable follows it
         in its LOAD segment. Otherwise a 16 KB device makes that data read-only too and the app crashes.
  zip    in an APK, a library stored uncompressed starts on a 16 KB boundary of the file. Locus compresses
         its libraries (useLegacyPackaging = true), and a compressed one is unpacked at install.

A bundle must also ask Play for that zip alignment: its BundleConfig.pb says PAGE_ALIGNMENT_16K, what
`bundletool dump config --bundle=X.aab | grep alignment` prints.

32-bit libraries are named but not checked: 16 KB pages exist on 64-bit devices only. An archive with no
64-bit library at all fails, because then nothing was checked.

Usage: tools/check_page_size.py ARCHIVE...
Exit codes: 0 all ready, 1 something isn't, 2 an archive can't be read. Reads no signature and needs no key.
Standard library only.
"""
import re
import struct
import sys
import zipfile

PAGE = 16 * 1024
ABIS_64 = ("arm64-v8a", "x86_64")
APK_LIBRARY = re.compile(r"lib/([^/]+)/[^/]+")
BUNDLE_LIBRARY = re.compile(r"[^/]+/lib/([^/]+)/[^/]+")  # under its module
BUNDLE_CONFIG = "BundleConfig.pb"
PT_LOAD, PT_GNU_RELRO, PF_W = 1, 0x6474E552, 2
# bundletool's config.proto: BundleConfig.optimizations = 2, Optimizations.uncompress_native_libraries = 2,
# UncompressNativeLibraries.alignment = 2 (https://github.com/google/bundletool/blob/master/src/main/proto/config.proto).
ALIGNMENT_PATH = (2, 2, 2)
ALIGNMENTS = {0: "PAGE_ALIGNMENT_UNSPECIFIED", 1: "PAGE_ALIGNMENT_4K", 2: "PAGE_ALIGNMENT_16K", 3: "PAGE_ALIGNMENT_64K"}
READY_ALIGNMENTS = (2, 3)


def segments(data):
    """[(type, flags, vaddr, memsz, align)] of a 64-bit little-endian ELF file, or ValueError."""
    if data[:4] != b"\x7fELF":
        raise ValueError("not an ELF file")
    if data[4:6] != b"\x02\x01":
        raise ValueError("not a 64-bit little-endian ELF file")
    try:
        offset, = struct.unpack_from("<Q", data, 32)
        size, count = struct.unpack_from("<HH", data, 54)
        found = []
        for i in range(count):
            kind, flags, _, vaddr, _, _, memsz, align = struct.unpack_from("<IIQQQQQQ", data, offset + i * size)
            found.append((kind, flags, vaddr, memsz, align))
    except struct.error as e:
        raise ValueError(f"cut-off ELF file ({e})") from None
    return found


def power(n):
    return f"2**{n.bit_length() - 1}" if n and n & (n - 1) == 0 else str(n)


def relro_problem(relro, loads):
    """Why one GNU_RELRO segment breaks on 16 KB pages, or None (the page's "Verify 16 KB compliance for RELRO")."""
    start, end = relro[2], relro[2] + relro[3]
    if end % PAGE == 0:
        return None
    for _, flags, vaddr, memsz, _ in loads:
        if vaddr <= start < vaddr + memsz:
            if flags & PF_W and end < vaddr + memsz:
                return f"RELRO ends at {end:#x}, not on a 16 KB boundary, and writable data follows it"
            return None
    return "RELRO is outside every LOAD segment"


def check_elf(data):
    """(the LOAD alignments as text, [problems]) of one library."""
    try:
        found = segments(data)
    except ValueError as e:
        return "-", [str(e)]
    loads = [s for s in found if s[0] == PT_LOAD]
    if not loads:
        return "-", ["no LOAD segment"]
    problems = []
    low = sorted({s[4] for s in loads if s[4] < PAGE or s[4] % PAGE})
    if low:
        problems.append(f"LOAD aligned to {', '.join(map(power, low))}, needs 2**14 or more")
    problems += [p for p in (relro_problem(s, loads) for s in found if s[0] == PT_GNU_RELRO) if p]
    return " ".join(power(s[4]) for s in loads), problems


def data_offset(archive, info):
    """Where an entry's bytes start in the file: after its local header, whose extra field may differ."""
    archive.fp.seek(info.header_offset)
    header = archive.fp.read(30)
    name, extra = struct.unpack("<HH", header[26:30])
    return info.header_offset + 30 + name + extra


def varint(data, at):
    value = shift = 0
    while True:
        if at >= len(data) or shift > 63:
            raise ValueError("cut-off protobuf")
        byte = data[at]
        value |= (byte & 0x7F) << shift
        at, shift = at + 1, shift + 7
        if byte < 0x80:
            return value, at


def fields(data):
    """(number, value) of each field of one protobuf message: an int, or bytes when length-delimited."""
    at = 0
    while at < len(data):
        key, at = varint(data, at)
        wire = key & 7
        if wire == 0:
            value, at = varint(data, at)
        elif wire in (1, 2, 5):
            size, at = varint(data, at) if wire == 2 else ({1: 8, 5: 4}[wire], at)
            value, at = data[at:at + size], at + size
            if at > len(data):
                raise ValueError("cut-off protobuf")
        else:
            raise ValueError(f"unknown protobuf wire type {wire}")
        yield key >> 3, value


def bundle_alignment(config):
    """The number of the PageAlignment a BundleConfig.pb asks for; 0 when it says nothing."""
    # A message field given twice is merged, which for these bytes is the same as joining them.
    for number in ALIGNMENT_PATH[:-1]:
        config = b"".join(v for n, v in fields(config) if n == number and isinstance(v, bytes))
    return ([v for n, v in fields(config) if n == ALIGNMENT_PATH[-1] and isinstance(v, int)] or [0])[-1]


def check_archive(path):
    """Prints a line per library; returns how many things aren't ready."""
    print(f"{path}:")
    checked, bad = 0, 0
    with zipfile.ZipFile(path) as z:
        is_bundle = BUNDLE_CONFIG in z.namelist()
        library = BUNDLE_LIBRARY if is_bundle else APK_LIBRARY
        for info in sorted(z.infolist(), key=lambda i: i.filename):
            match = library.fullmatch(info.filename)
            if not match:
                continue
            if match[1] not in ABIS_64:
                print(f"  skip  {info.filename}: {match[1]} isn't a 64-bit ABI")
                continue
            loads, problems = check_elf(z.read(info))
            if not is_bundle and info.compress_type == zipfile.ZIP_STORED and data_offset(z, info) % PAGE:
                problems.append("stored uncompressed, but not on a 16 KB boundary of the APK")
            checked += 1
            bad += bool(problems)
            print(f"  {'FAIL' if problems else 'ok  '}  {info.filename}: LOAD {loads}" + "".join(f"; {p}" for p in problems))
        if is_bundle:
            number = bundle_alignment(z.read(BUNDLE_CONFIG))
            ready = number in READY_ALIGNMENTS
            bad += not ready
            print(f"  {'ok  ' if ready else 'FAIL'}  {BUNDLE_CONFIG}: {ALIGNMENTS.get(number, number)}"
                  + ("" if ready else ", needs PAGE_ALIGNMENT_16K"))
    if not checked:
        print(f"  FAIL  no native library for {' or '.join(ABIS_64)}: nothing was checked")
        bad += 1
    print(f"{checked} 64-bit native libraries checked, {bad} problem(s).")
    return bad


def main(argv):
    if not argv or any(a.startswith("-") for a in argv):
        print(__doc__)
        return 2
    bad = []
    for path in argv:
        try:
            if check_archive(path):
                bad.append(path)
        except Exception as e:  # noqa: BLE001 - OSError, BadZipFile, zlib.error, a broken BundleConfig.pb
            print(f"::error::check_page_size: cannot read {path}: {e}")
            return 2
    for path in bad:
        print(f"::error::{path} isn't ready for 16 KB pages: see the FAIL lines above "
              '(docs/RELEASING.md, "16 KB pages").')
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
