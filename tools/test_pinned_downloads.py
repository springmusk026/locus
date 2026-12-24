"""Tests for tools/pinned_downloads.py. Run: python3 -m unittest discover -s tools -p 'test_*.py'

No network: every request goes to saved responses. The headers below are real (curl -sI, 2026-12-22),
with the signed parts of CDN addresses cut off and unrelated headers left out.
"""

import base64
import contextlib
import io
import json
import os
import shutil
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import pinned_downloads as pd  # noqa: E402

E2B = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/0cf3bf1bda4b23e529296ca85ea8ba97807e027c/gemma-4-E2B-it.litertlm"
E2B_MAIN = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm"
E2B_SHA, E2B_SIZE = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c", 2588147712
HF_CDN = "https://us.aws.cdn.hf.co/xet-bridge-us/69c476dababacb9018e97cfa/ee3c29acd58e68bea04006a144cd2e40b3b34dcf5c08200a013744c518b15115"
HF_302 = {  # the pinned revision's first hop
    "content-type": "text/plain; charset=utf-8", "content-length": "1070", "location": HF_CDN + "?response-content-disposition=inline",
    "x-powered-by": "huggingface-moon", "ratelimit": '"resolvers";r=2997;t=196', "ratelimit-policy": '"fixed window";"resolvers";q=3000;w=300',
    "x-repo-commit": "0cf3bf1bda4b23e529296ca85ea8ba97807e027c", "accept-ranges": "bytes", "x-linked-size": "2588147712",
    "x-linked-etag": '"181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c"', "cache-control": "no-store",
    "x-xet-hash": "ee3c29acd58e68bea04006a144cd2e40b3b34dcf5c08200a013744c518b15115",
}
HF_CDN_200 = {"content-type": "application/octet-stream", "accept-ranges": "bytes", "content-length": "2588147712",
              "etag": '"ee3c29acd58e68bea04006a144cd2e40b3b34dcf5c08200a013744c518b15115"', "x-hf-cdn-pop": "aws-ap-southeast-1"}
HF_MAIN_302 = {  # issue #779: what resolve/main serves now, while the code pinned 18193810… on main
    "location": "https://us.aws.cdn.hf.co/xet-bridge-us/69c476dababacb9018e97cfa/c74a64c7d17d9682caf285ee2daff5aac8688f80b12392",
    "x-repo-commit": "c6a1202a829ddd234650c1adaebfa7215c935c8b", "x-linked-size": "2481831936",
    "x-linked-etag": '"3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415"',
}
HF_401 = {"content-type": "text/plain; charset=utf-8", "content-length": "29", "x-error-message": "Invalid username or password.",
          "www-authenticate": 'Bearer realm="Authentication required", charset="UTF-8"'}

CLAUDE = "https://github.com/agentclientprotocol/claude-agent-acp/releases/download/v0.118.1/claude-agent-acp-linux-arm64-musl.tar.gz"
CLAUDE_SHA = "61078c8cdcb82e9ace63b7ab7ba6910e2b5d526069ca95c0ab8615f3d93d771b"
GH_ASSET = "https://release-assets.githubusercontent.com/github-production-release-asset/1045440192/90747dc3-5834-4b00-92ca-84c427eecba9"
GH_302 = {"content-type": "text/html; charset=utf-8", "location": GH_ASSET + "?sp=r&sv=2018-11-09", "server": "github.com", "content-length": "0"}
GH_200 = {"last-modified": "Wed, 16 Dec 2026 14:27:00 GMT", "etag": '"0x8DF5B80A5CBE98D"', "server": "Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0",
          "content-type": "application/octet-stream", "content-length": "202856564"}
GH_TAG_API = "https://api.github.com/repos/agentclientprotocol/claude-agent-acp/releases/tags/v0.118.1"
GH_RELEASE = {"tag_name": "v0.118.1", "published_at": "2026-12-16T14:24:14Z", "assets": [
    {"name": "claude-agent-acp-linux-arm64-musl.tar.gz", "size": 202856564, "digest": "sha256:" + CLAUDE_SHA, "updated_at": "2026-12-16T14:27:00Z",
     "state": "uploaded", "browser_download_url": CLAUDE}]}

KIRO = "https://prod.download.cli.kiro.dev/stable/3.11.1/kirocli-aarch64-linux-musl.zip"
KIRO_SHA = "b19d27e7dea45ee219a45482c7a9bd05f34bc3565f0d4270581db9ba768b5f70"
KIRO_200 = {"content-type": "binary/octet-stream", "content-length": "140151347", "server": "AmazonS3",
            "last-modified": "Wed, 16 Dec 2026 20:59:43 GMT", "etag": '"6edaacc2ccf979b710da21e1fd751fa8-17"'}
KIRO_403 = {"content-type": "application/xml", "server": "AmazonS3"}  # a file that isn't there
ALPINE = "https://dl-cdn.alpinelinux.org/alpine/v3.24/releases/aarch64/alpine-minirootfs-3.24.3-aarch64.tar.gz"
ALPINE_SHA = "4d3f80afaebd447c5591a63a73bde380a149fe8b2d85488cafabb2ff97551f50"
ALPINE_200 = {"content-type": "application/octet-stream", "etag": '"6ad934df-3d7e2f"', "last-modified": "Wed, 21 Oct 2026 21:55:43 GMT",
              "server": "nginx/1.27.5", "content-length": "4029999"}

COPILOT = "https://registry.npmjs.org/@github/copilot/-/copilot-1.0.128.tgz"
COPILOT_INTEGRITY = "sha512-C7adydGy0vHs8Pf2B3h87cZVWGVoya8+Lgo9Ui3OisQ48nxSw9EbDsW8VkW+c28K69sy4CB3JiH7BHzJbhMoQw=="
NPM_200 = {"content-type": "application/octet-stream", "cf-cache-status": "HIT", "etag": '"ad5e3f678332610ec7696fd498cbac17"',
           "last-modified": "Wed, 16 Dec 2026 13:06:10 GMT", "server": "cloudflare"}
NPM_DOC = {"name": "@github/copilot", "version": "1.0.128", "dist": {"integrity": COPILOT_INTEGRITY, "tarball": COPILOT}}

NOW = 1797935857  # 2026-12-22 10:37 UTC, when the headers above were saved
HEX40, A64, B64 = "0123456789abcdef0123456789abcdef01234567", "a" * 64, "b" * 64
INTEGRITY = "sha512-" + base64.b64encode(bytes(range(64))).decode()


class Timeout(OSError):
    pass


class Fake:
    """Saved answers by (method, url): one Response, or a list used in turn (the last one repeats)."""

    def __init__(self, routes):
        self.routes, self.calls = {k: list(v) if isinstance(v, list) else [v] for k, v in routes.items()}, []

    def __call__(self, method, url, headers, body=None, timeout=None, limit=0):
        self.calls.append((method, url, dict(headers)))
        answers = self.routes.get((method, url))
        if answers is None:
            return pd.Response(404, {})
        a = answers.pop(0) if len(answers) > 1 else answers[0]
        if isinstance(a, Exception):
            raise a
        return a


def R(status, headers=None, body=b""):
    return pd.Response(status, dict(headers or {}), body if isinstance(body, bytes) else json.dumps(body).encode())


class Clock:
    def __init__(self):
        self.t, self.slept = 1000.0, []

    def sleep(self, s):
        self.slept.append(s)
        self.t += s


def ctx(routes, env=None, clock=None):
    clock = clock or Clock()
    fake = Fake(routes)
    c = pd.Ctx(http=fake, sleep=clock.sleep, clock=lambda: clock.t, wall=lambda: NOW, env=env or {})
    c.fake, c.clock_ = fake, clock
    return c


def pin(url, digest, size=None, **kw):
    return pd._pin(kw.pop("id", "p"), url, digest, "f.kt", 1, size, **kw)


E2B_PIN = pin(E2B, E2B_SHA, E2B_SIZE, id="gemma-4-e2b")
HF_OK = {("HEAD", E2B): R(302, HF_302), ("HEAD", HF_CDN + "?response-content-disposition=inline"): R(200, HF_CDN_200)}
GH_OK = {("HEAD", CLAUDE): R(302, GH_302), ("HEAD", GH_ASSET + "?sp=r&sv=2018-11-09"): R(200, GH_200), ("GET", GH_TAG_API): R(200, {}, GH_RELEASE)}
NPM_OK = {("HEAD", COPILOT): R(200, NPM_200), ("GET", "https://registry.npmjs.org/@github/copilot/1.0.128"): R(200, {}, NPM_DOC)}
KIRO_OK = {("HEAD", KIRO): R(200, KIRO_200), ("GET", KIRO + ".sha256"): R(200, {}, KIRO_SHA.encode())}
GH_PIN, KIRO_PIN = pin(CLAUDE, CLAUDE_SHA, id="claude-acp-arm64"), pin(KIRO, KIRO_SHA, id="kiro-arm64")
NPM_PIN = pin(COPILOT, base64.b64decode(COPILOT_INTEGRITY[7:]).hex(), id="@github/copilot", integrity=COPILOT_INTEGRITY, version="1.0.128")


def check(p, routes, **kw):
    c = ctx(routes, **kw)
    return pd.check_pin(c, p), c


# ---- A small repository for the parser ---------------------------------------------------------------

ONDEVICE_KT = '''package dev.locus.core.ondevice
/** An `OnDeviceModel(id = "doc", …)` in a comment is not a pin. */
data class OnDeviceModel(val id: String, val url: String, val sizeBytes: Long, val sha256: String)
object OnDeviceCatalog {
    val models = listOf(
        // OnDeviceModel(id = "old", url = "https://huggingface.co/o/old/resolve/main/old.litertlm", sizeBytes = 1, sha256 = "%(b)s"),
        /* a block /* nested */ comment */
        OnDeviceModel(
            sha256 = "%(a)s",
            id = "m1", // "the id"
            url = "https://huggingface.co/o/r/resolve/%(rev)s/m1.litertlm",
            sizeBytes = 2_588_147_712L,
        ),
    )
}
''' % {"a": A64, "b": B64, "rev": HEX40}
CATALOG_JSON = json.dumps({"checked": "2026-11-03", "models": [
    {"id": "g1", "repo": "o/g", "file": "g1.gguf", "revision": HEX40, "sizeBytes": 10, "sha256": "c" * 64}]}, indent=2)
ALPINE_KT = '''internal enum class AlpineImage(val url: String, val sha256: String) {
    AARCH64(
        "https://dl-cdn.alpinelinux.org/alpine/v3.24/releases/aarch64/alpine-minirootfs-3.24.3-aarch64.tar.gz",
        "%s",
    ),
    ;
    fun download(url: String) = url
}
''' % ("d" * 64)
AGENTS_KT = '''object AgentCatalog {
    class NpmPackage(val name: String, val version: String, val integrity: String) {
        val tarball: String get() = "https://registry.npmjs.org/$name/-/${name.substringAfterLast('/')}-$version.tgz"
    }
    internal val PKG = NpmPackage("@scope/pkg", "1.2.3", "%(i)s")
    private fun download(id: String, arm64: Pair<String, String>, x64: Pair<String, String>, path: String): String = "${arm64.first}"
    val tool = download(
        "tool",
        "https://github.com/o/r/releases/download/v1/a.tar.gz" to "%(e)s",
        x64 = "https://github.com/o/r/releases/download/v1/b.tar.gz" to "%(f)s",
        path = "bin/tool",
    )
}
''' % {"i": INTEGRITY, "e": "e" * 64, "f": "f" * 64}
EXTRA = {
    "core/testing/src/main/kotlin/dev/locus/core/testing/FakeUpdates.kt":
        'object FakeUpdates { const val RELEASE_KEY = "0fc4ab07aa5522dfabac92d818fd5cf075ead96da4e2b40a757ac80541490e1b" }\n',
    "core/ondevice/src/main/kotlin/dev/locus/core/ondevice/gguf/HfHub.kt":
        'data class HfFileRef(val repo: String) {\n    val resolveUrl: String get() = '
        '"https://${HfHub.HOST}/$repo/resolve/${HfHub.encode(revision)}/${HfHub.encodePath(path)}"\n}\n',
}


class Repo:
    def __init__(self, **changes):
        self.root = tempfile.mkdtemp()
        files = {pd.ONDEVICE: ONDEVICE_KT, pd.CATALOG: CATALOG_JSON, pd.ALPINE: ALPINE_KT, pd.AGENTS: AGENTS_KT, **EXTRA}
        for path, text in {**files, **changes}.items():
            os.makedirs(os.path.join(self.root, os.path.dirname(path)), exist_ok=True)
            with open(os.path.join(self.root, path), "w") as f:
                f.write(text)

    def __enter__(self):
        return pd.read_pins(self.root)

    def __exit__(self, *exc):
        shutil.rmtree(self.root)


DUPLICATE = (f'        OnDeviceModel(id = "m1", url = "https://huggingface.co/o/r/resolve/{HEX40}/m2.litertlm", sizeBytes = 1, sha256 = "{B64}"),\n'
             "    )\n}")


class ParserTest(unittest.TestCase):
    def errors(self, **changes):
        with Repo(**changes) as (_, errors):
            return errors

    def test_the_real_repository_parses_and_every_source_has_entries(self):
        pins, errors = pd.read_pins()
        self.assertEqual(errors, [])
        self.assertEqual({p.file for p in pins}, {pd.ONDEVICE, pd.CATALOG, pd.ALPINE, pd.AGENTS})
        self.assertTrue(any(p.integrity for p in pins) and any("/releases/download/" in p.url for p in pins))
        self.assertTrue(any(p.id == "@google/gemini-cli" for p in pins), "the legacy agent's package counts too")

    def test_the_small_repository(self):
        with Repo() as (pins, errors):
            self.assertEqual(errors, [])
            by = {p.id: p for p in pins}
            self.assertEqual(set(by), {"m1", "g1", "alpine-aarch64", "tool-arm64", "tool-x64", "@scope/pkg"})
            self.assertEqual((by["m1"].size, by["m1"].digest, by["m1"].line), (2588147712, A64, 8))  # underscores, L, another order
            self.assertEqual(by["g1"].url, f"https://huggingface.co/o/g/resolve/{HEX40}/g1.gguf")
            self.assertEqual(by["@scope/pkg"].url, "https://registry.npmjs.org/@scope/pkg/-/pkg-1.2.3.tgz")
            self.assertEqual(by["@scope/pkg"].digest, bytes(range(64)).hex())
            self.assertEqual((by["tool-x64"].digest, by["tool-x64"].line), ("f" * 64, 10))

    def test_the_tokenizer_knows_strings_templates_and_comments(self):
        toks = pd.tokenize('val a = "https://x//y" // "c"\nval b = "${f("}")}" + """raw "x" $c""" /* "d" */ + \'"\'')
        self.assertEqual([(t.text, t.tmpl) for t in toks if t.kind == "str"], [("https://x//y", False), ('${f("}")}', True), ('raw "x" $c', True)])
        self.assertEqual(pd.tokenize('"a\\"b\\u0041"')[0].value, 'a"bA')

    def test_each_loud_failure_names_the_file_line_and_reason(self):
        cases = {
            "no sizeBytes": (pd.ONDEVICE, ONDEVICE_KT.replace("sizeBytes = 2_588_147_712L,", "")),
            "has a $ template": (pd.ONDEVICE, ONDEVICE_KT.replace('/m1.litertlm"', '/$name"')),
            "isn't a 40-hex commit": (pd.ONDEVICE, ONDEVICE_KT.replace(HEX40, "main")),
            "isn't 64 lowercase hex": (pd.ONDEVICE, ONDEVICE_KT.replace(f'"{A64}"', '"abc"')),
            "duplicate m1": (pd.ONDEVICE, ONDEVICE_KT.replace("    )\n}", DUPLICATE)),
            "no entries found": (pd.ALPINE, ALPINE_KT.split("    AARCH64(")[0] + "    ;\n}\n"),
            "revision 'main' isn't": (pd.CATALOG, CATALOG_JSON.replace(HEX40, "main")),
            "positional argument": (pd.ONDEVICE, ONDEVICE_KT.replace('id = "m1"', '"m1"')),
            "no \"url\" to \"sha\" pair": (pd.AGENTS, AGENTS_KT.replace(" to ", " + ")),
            "sha512 integrity isn't valid": (pd.AGENTS, AGENTS_KT.replace(INTEGRITY, "sha1-abc")),
        }
        for reason, (path, text) in cases.items():
            with self.subTest(reason):
                errors = self.errors(**{path: text})
                self.assertTrue(any(e.startswith(path + ":") and reason in e and e.split(":")[1].isdigit() for e in errors), errors)

    def test_the_sweep_catches_a_pin_no_rule_reads(self):
        stray = 'object New {\n    val u = "https://example.com/v2/tool-linux.tar.gz"\n    val h = "%s"\n}\n' % ("9" * 64)
        errors = self.errors(**{"feature/x/src/main/kotlin/New.kt": stray, "feature/x/src/test/kotlin/T.kt": stray})
        self.assertEqual(errors, [f"feature/x/src/main/kotlin/New.kt:{n}: {v!r} looks like a pinned download but no rule reads it"
                                  for n, v in ((2, "https://example.com/v2/tool-linux.tar.gz"), (3, "9" * 64))])

    def test_a_changed_url_rule_fails_the_allowlist(self):
        errors = self.errors(**{pd.AGENTS: AGENTS_KT.replace("-$version.tgz", "-v$version.tgz")})
        self.assertTrue(any("is no longer there: update ALLOWED" in e for e in errors), errors)
        self.assertTrue(any("looks like a pinned download but no rule reads it" in e for e in errors), errors)


class CheckTest(unittest.TestCase):
    def assertNoGetToPins(self, c, *pins):
        self.assertFalse([u for m, u, _ in c.fake.calls if m != "HEAD" and u in {p.url for p in pins}])

    def test_hugging_face_match(self):
        r, c = check(E2B_PIN, HF_OK)
        self.assertEqual(r.result, "OK", r.proof)
        self.assertIn("equals the pinned SHA-256 and size", r.proof)
        self.assertNoGetToPins(c, E2B_PIN)
        self.assertEqual({h["User-Agent"] for _, _, h in c.fake.calls}, {"Locus-pinned-downloads/1"})

    def test_hugging_face_changed_hash_or_size(self):
        for field, value in (("x-linked-etag", '"' + B64 + '"'), ("x-linked-size", "2588147713")):
            with self.subTest(field):
                r, c = check(E2B_PIN, {**HF_OK, ("HEAD", E2B): R(302, {**HF_302, field: value})})
                self.assertEqual(r.result, "BROKEN", r.proof)
                self.assertEqual(c.clock_.slept, [5], "confirmed once after a pause")

    def test_incident_779_the_file_on_main_changed(self):
        p = pd.Pin("gemma-4-e2b", E2B_MAIN, E2B_SHA, "sha256", "f.kt", 1, E2B_SIZE)  # the old pin, on main (now a parse error)
        r, _ = check(p, {("HEAD", E2B_MAIN): R(302, HF_MAIN_302), ("HEAD", HF_MAIN_302["location"]): R(200, {})})
        self.assertEqual(r.result, "BROKEN")
        for text in ("3bbd6af6e175", "2481831936", "18193810"):
            self.assertIn(text, r.proof)

    def test_incident_780_and_other_dead_answers(self):
        cases = {"404 (#780)": (GH_PIN, {("HEAD", CLAUDE): R(404, {"content-type": "text/plain"})}),
                 "Hugging Face 401 for a deleted repo": (E2B_PIN, {("HEAD", E2B): R(401, HF_401)}),
                 "Kiro 403 for a missing file": (KIRO_PIN, {("HEAD", KIRO): R(403, KIRO_403)}),
                 "404 after a redirect": (GH_PIN, {("HEAD", CLAUDE): R(302, GH_302), ("HEAD", GH_ASSET + "?sp=r&sv=2018-11-09"): R(404, {})})}
        for name, (p, routes) in cases.items():
            with self.subTest(name):
                r, c = check(p, {**routes, ("GET", GH_TAG_API): R(200, {}, GH_RELEASE)})
                self.assertEqual(r.result, "BROKEN", r.proof)
                self.assertTrue(r.proof.startswith("gone:"))
                self.assertFalse([u for m, u, _ in c.fake.calls if m == "GET"], "a dead file is broken whatever the record says")

    def test_rate_limited_403_is_unchecked(self):
        r, c = check(GH_PIN, {("HEAD", CLAUDE): R(403, {"x-ratelimit-remaining": "0"})})
        self.assertEqual((r.result, c.clock_.slept), ("UNCHECKED", [5, 15]))

    def test_429_then_ok_honours_a_short_retry_after(self):
        r, c = check(KIRO_PIN, {**KIRO_OK, ("HEAD", KIRO): [R(429, {"retry-after": "7"}), R(200, KIRO_200)]})
        self.assertEqual((r.result, c.clock_.slept), ("OK", [7]))
        r, c = check(KIRO_PIN, {**KIRO_OK, ("HEAD", KIRO): [R(503, {"retry-after": "3600"}), R(200, KIRO_200)]})
        self.assertEqual((r.result, c.clock_.slept), ("OK", [30]))

    def test_three_timeouts_are_unchecked(self):
        r, c = check(KIRO_PIN, {("HEAD", KIRO): Timeout("timed out")})
        self.assertEqual((r.result, c.clock_.slept, len(c.fake.calls)), ("UNCHECKED", [5, 15], 3))
        self.assertIn("timed out", r.proof)

    def test_a_single_odd_404_then_ok_is_ok(self):
        r, c = check(KIRO_PIN, {**KIRO_OK, ("HEAD", KIRO): [R(404, {}), R(200, KIRO_200)]})
        self.assertEqual(r.result, "OK", r.proof)
        r, c = check(KIRO_PIN, {**KIRO_OK, ("HEAD", KIRO): [R(500, {}), R(500, {}), R(404, {}), R(500, {})]})
        self.assertEqual(r.result, "UNCHECKED", "a 404 that the repeat didn't confirm")

    def test_moved_301_and_a_hugging_face_rename_307(self):
        new = "https://github.com/agentclientprotocol/claude-acp/releases/download/v0.118.1/claude-agent-acp-linux-arm64-musl.tar.gz"
        r, _ = check(GH_PIN, {**GH_OK, ("HEAD", CLAUDE): R(301, {"location": new}), ("HEAD", new): R(302, GH_302)})
        self.assertEqual(r.result, "BROKEN")
        self.assertIn("moved: the pinned address redirects (301) to " + new, r.proof)
        self.assertIn("still answers", r.proof)
        renamed = E2B.replace("litert-community/", "google/")
        r, _ = check(E2B_PIN, {**HF_OK, ("HEAD", E2B): R(307, {"location": renamed[len("https://huggingface.co"):]}),
                               ("HEAD", renamed): R(302, HF_302)})
        self.assertEqual(r.result, "BROKEN")
        self.assertIn("redirects (307) to " + renamed, r.proof)

    def test_missing_hugging_face_headers_are_unchecked(self):
        bare = {k: v for k, v in HF_302.items() if not k.startswith("x-")}
        r, _ = check(E2B_PIN, {**HF_OK, ("HEAD", E2B): R(302, bare)})
        self.assertEqual(r.result, "UNCHECKED")

    def test_records(self):
        cases = {
            "Kiro's .sha256 matches": (KIRO_PIN, KIRO_OK, "OK", "lists the pinned hash"),
            "no .sha256 (S3 403)": (KIRO_PIN, {**KIRO_OK, ("GET", KIRO + ".sha256"): R(403, KIRO_403)}, "OK", "proves only that it answers"),
            "a .sha256 with a filename": (pin(ALPINE, ALPINE_SHA), {("HEAD", ALPINE): R(200, ALPINE_200), ("GET", ALPINE + ".sha256"):
                                          R(200, {}, f"{ALPINE_SHA}  alpine-minirootfs-3.24.3-aarch64.tar.gz\n".encode())}, "OK", "lists"),
            "a .sha256 that differs": (KIRO_PIN, {**KIRO_OK, ("GET", KIRO + ".sha256"): R(200, {}, B64.encode())}, "BROKEN", "changed"),
            "an unreadable .sha256": (KIRO_PIN, {**KIRO_OK, ("GET", KIRO + ".sha256"): R(200, {}, b"<html>")}, "UNCHECKED", "couldn't be read"),
            "a failing record": (KIRO_PIN, {**KIRO_OK, ("GET", KIRO + ".sha256"): R(502, {})}, "UNCHECKED", "answered 502"),
            "GitHub digest matches": (GH_PIN, GH_OK, "OK", "GitHub's record of release asset"),
            "GitHub digest mismatch": (GH_PIN, {**GH_OK, ("GET", GH_TAG_API): R(200, {}, {"assets": [{**GH_RELEASE["assets"][0],
                                       "digest": "sha256:" + B64}]})}, "BROKEN", "changed: GitHub's asset record gives digest"),
            "GitHub size mismatch": (GH_PIN, {**GH_OK, ("GET", GH_TAG_API): R(200, {}, {"assets": [{**GH_RELEASE["assets"][0], "size": 1}]})},
                                     "BROKEN", "Content-Length"),
            "GitHub without a digest": (GH_PIN, {**GH_OK, ("GET", GH_TAG_API): R(200, {}, {"assets": [{**GH_RELEASE["assets"][0],
                                        "digest": None}]})}, "OK", "only that it answers"),
            "npm matches": (NPM_PIN, NPM_OK, "OK", "dist.integrity, dist.tarball"),
            "npm integrity mismatch": (NPM_PIN, {**NPM_OK, ("GET", "https://registry.npmjs.org/@github/copilot/1.0.128"): R(200, {}, {
                **NPM_DOC, "dist": {**NPM_DOC["dist"], "integrity": INTEGRITY}})}, "BROKEN", "changed: npm's dist.integrity"),
        }
        for name, (p, routes, result, text) in cases.items():
            with self.subTest(name):
                r, c = check(p, routes)
                self.assertEqual(r.result, result, r.proof)
                self.assertIn(text, r.proof)
                self.assertNoGetToPins(c, p)

    def test_the_token_goes_only_to_api_github_com(self):
        _, c = check(GH_PIN, GH_OK, env={"GH_TOKEN": "secret"})
        sent = {u.split("/")[2]: "Authorization" in h for _, u, h in c.fake.calls}
        self.assertEqual(sent, {"github.com": False, "release-assets.githubusercontent.com": False, "api.github.com": True})

    def test_only_https(self):
        r, _ = check(KIRO_PIN, {("HEAD", KIRO): R(302, {"location": "http://prod.download.cli.kiro.dev/x.zip"})})
        self.assertEqual(r.result, "UNCHECKED")
        self.assertIn("not an https address", r.proof)

    def test_the_time_budget(self):
        clock = Clock()
        c = ctx({("HEAD", KIRO): Timeout("timed out")}, clock=clock)
        clock.t = c.deadline - 3
        r = pd.check_pin(c, KIRO_PIN)
        self.assertEqual((r.result, len(c.fake.calls)), ("UNCHECKED", 1))
        self.assertIn("time budget ran out; the last answer: HEAD failed", r.proof)
        clock.t = c.deadline
        results = pd.check_all(c, [E2B_PIN, GH_PIN])
        self.assertEqual([r.result for r in results], ["UNCHECKED", "UNCHECKED"])
        self.assertEqual(len(c.fake.calls), 1, "nothing is asked once the budget is used up")

    def test_a_redirect_loop_is_unchecked(self):
        r, _ = check(KIRO_PIN, {("HEAD", KIRO): R(302, {"location": KIRO})})
        self.assertIn("redirect loop", r.proof)


class NoticeTest(unittest.TestCase):
    def notices(self, results, routes):
        return pd.find_notices(ctx(routes), results)

    def test_versions_compare_numerically(self):
        self.assertTrue(pd.newer("1.10.0", "1.9.9"))
        self.assertTrue(pd.newer("v0.119.1", "v0.118.1"))
        self.assertFalse(pd.newer("1.0.128", "1.0.128"))
        self.assertFalse(pd.newer("1.0", "1.0.0"))
        self.assertFalse(pd.newer("0.9", "1.0"))
        self.assertIsNone(pd.newer("latest", "1.0"))

    def test_npm_newer_older_equal_and_deprecated(self):
        tags = "https://registry.npmjs.org/-/package/@github/copilot/dist-tags"
        r = pd._res(NPM_PIN, "OK", "", last_modified="Wed, 16 Dec 2026 13:06:10 GMT")
        for latest, expected in (("1.0.129", "npm's latest @github/copilot is 1.0.129, Locus pins 1.0.128."), ("1.0.127", None), ("1.0.128", None)):
            with self.subTest(latest):
                found = self.notices([r], {("GET", tags): R(200, {}, {"latest": latest, "prerelease": "1.0.130-3"})})
                self.assertEqual([n["template"].split(": ", 1)[1].replace("{}", "%s") % tuple(n["args"][1:]) for n in found],
                                 [expected] if expected else [])
        r.extra["deprecated"] = "use something else"
        found = self.notices([r], {("GET", tags): R(200, {}, {"latest": "1.0.128"})})
        self.assertIn("deprecated", found[0]["template"])

    def test_far_behind(self):
        tags = "https://registry.npmjs.org/-/package/@github/copilot/dist-tags"
        r = pd._res(NPM_PIN, "OK", "", last_modified="Wed, 16 Dec 2026 13:06:10 GMT")
        self.assertTrue(self.notices([r], {("GET", tags): R(200, {}, {"latest": "2.0.0"})})[0]["template"].startswith("{}: far behind:"))
        latest = "https://api.github.com/repos/agentclientprotocol/claude-agent-acp/releases/latest"
        old = [pd._res(GH_PIN, "OK", "", updated_at="2026-09-01T00:00:00Z"), pd._res(pin(CLAUDE.replace("arm64", "x64"), B64, id="claude-acp-x64"), "OK", "")]
        found = self.notices(old, {("GET", latest): R(200, {}, {"tag_name": "v0.119.1"})})
        self.assertEqual(len(found), 1, "two CPUs of one release give one notice")
        self.assertEqual(found[0]["args"][:2], ["claude-acp-arm64", "claude-acp-x64"])
        self.assertIn("far behind", found[0]["template"])
        self.assertIn("112 days old", found[0]["template"])

    def test_hugging_face_main(self):
        r = pd._res(E2B_PIN, "OK", "")
        found = self.notices([r], {("HEAD", E2B_MAIN): R(302, HF_MAIN_302)})
        self.assertIn("main now serves a different file", found[0]["template"])
        self.assertIn("3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415", found[0]["args"])
        readme_only = {**HF_302, "x-repo-commit": "c6a1202a829ddd234650c1adaebfa7215c935c8b"}
        self.assertEqual(self.notices([r], {("HEAD", E2B_MAIN): R(302, readme_only)}), [])
        self.assertIn("no longer has", self.notices([r], {("HEAD", E2B_MAIN): R(404, {})})[0]["template"])

    def test_alpine_kiro_unknown_and_failures(self):
        yaml = ("-\n  title: \"Raspberry Pi\"\n  branch: v3.25\n  version: 3.25.1\n  flavor: alpine-rpi\n"
                "-\n  title: \"Mini root filesystem\"\n  branch: v3.25\n  arch: aarch64\n  version: 3.25.1\n  flavor: alpine-minirootfs\n"
                "  file: alpine-minirootfs-3.25.1-aarch64.tar.gz\n").encode()
        a = pd._res(pin(ALPINE, ALPINE_SHA, id="alpine-aarch64"), "OK", "", last_modified="Wed, 21 Oct 2026 21:55:43 GMT")
        found = self.notices([a], {("GET", "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/aarch64/latest-releases.yaml"): R(200, {}, yaml)})
        self.assertEqual(found[0]["args"][1:], ["3.25.1", "3.24.3"])
        self.assertIn("on a new branch (v3.25)", found[0]["template"])
        k = pd._res(KIRO_PIN, "OK", "")
        self.assertEqual(self.notices([k], {("GET", "https://prod.download.cli.kiro.dev/stable/latest/manifest.json"): R(200, {}, {"version": "3.11.1"})}), [])
        self.assertEqual(self.notices([k], {})[0]["kind"], "note")
        agy = pd._res(pin("https://storage.googleapis.com/antigravity-public/antigravity-cli/1.6.4-46/android-arm/x.tar.gz", A64, id="agy-android-arm64"), "OK", "")
        manifest = ("GET", "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json")
        self.assertEqual(self.notices([agy], {manifest: R(200, {}, {"version": "1.6.4"})}), [])
        self.assertEqual(self.notices([agy], {manifest: R(200, {}, {"version": "1.7.0"})})[0]["args"][1:], ["1.7.0", "1.6.4"])
        u = pd._res(pin("https://example.org/x.zip", A64, id="x"), "OK", "")
        self.assertIn("no rule for its newest version", self.notices([u], {})[0]["template"])


class FakeGitHub:
    """The issues API of one repository, enough for sync_issue."""

    def __init__(self, issues=(), fail_list=False):
        self.issues, self.comments, self.writes, self.fail_list = [dict(i) for i in issues], [], [], fail_list

    def __call__(self, method, url, headers, body=None, timeout=None, limit=0):
        path = url[len("https://api.github.com/repos/springmusk026/locus"):]
        data = json.loads(body) if body else None
        if method == "GET":
            if self.fail_list:
                return R(502, {})
            page = int(path.split("page=")[-1])
            return R(200, {}, self.issues[(page - 1) * 100:page * 100])
        self.writes.append((method, path, data))
        if path == "/issues":
            self.issues.append({"number": 900 + len(self.issues), "body": data["body"], "user": {"login": "github-actions[bot]"}})
            return R(201, {}, self.issues[-1])
        if path.endswith("/comments"):
            self.comments.append(data["body"])
            return R(201, {}, {})
        next(i for i in self.issues if path == f"/issues/{i['number']}")["body"] = data["body"]
        return R(200, {}, {})


def data(**results):
    rows = [{"id": i, "url": f"https://example.org/{i}.zip", "result": res, "template": "HEAD {} answered {}", "args": ["x", "404"]}
            for i, res in results.items()]
    return {"checked": "2026-12-22 10:37 UTC", "results": rows, "notices": [],
            "summary": {k: sum(r["result"] == k for r in rows) for k in ("OK", "BROKEN", "UNCHECKED")}}


class IssueTest(unittest.TestCase):
    def sync(self, gh, d):
        return pd.sync_issue(pd.Ctx(http=gh, env={"GH_TOKEN": "t"}), d, "springmusk026/locus", "https://github.com/run/1")

    def body(self, gh):
        return gh.issues[-1]["body"]

    def test_create_then_update_then_comment_when_the_set_changes(self):
        gh = FakeGitHub([{"number": 1, "body": "unrelated", "user": {"login": "someone"}}])
        self.assertEqual(self.sync(gh, data(a="BROKEN", b="OK")), "created issue #901")
        self.assertIn("<!-- pinned-downloads-set: a -->", self.body(gh))
        self.assertEqual(self.sync(gh, data(a="BROKEN", b="OK")), "updated issue #901; the broken pins are the same")
        self.assertEqual(gh.comments, [])
        self.assertEqual(self.sync(gh, data(a="BROKEN", b="BROKEN")), "updated issue #901 and commented")
        self.assertEqual(gh.comments, ["The broken pins changed: now `a`, `b`. ([run](https://github.com/run/1))"])

    def test_a_strangers_issue_or_a_pull_request_with_the_marker_is_ignored(self):
        gh = FakeGitHub([{"number": 5, "body": pd.MARKER + "<!-- pinned-downloads-set: a -->", "user": {"login": "mallory"}, "author_association": "NONE"},
                         {"number": 6, "body": pd.MARKER, "user": {"login": "github-actions[bot]"}, "pull_request": {}}])
        self.assertEqual(self.sync(gh, data(a="BROKEN")), "created issue #902")
        self.assertEqual(gh.issues[0]["body"], pd.MARKER + "<!-- pinned-downloads-set: a -->")

    def test_the_owners_issue_counts_and_unchecked_stays_listed(self):
        gh = FakeGitHub([{"number": 7, "body": pd.MARKER + "\n<!-- pinned-downloads-set: a -->", "user": {"login": "springmusk026"},
                          "author_association": "OWNER"}])
        self.assertEqual(self.sync(gh, data(a="UNCHECKED", b="OK")), "updated issue #7; the broken pins are the same")
        self.assertIn("| was broken, couldn't be checked | `a` |", self.body(gh))

    def test_recovery_comments_once_and_leaves_closing_to_a_person(self):
        gh = FakeGitHub([{"number": 8, "body": pd.MARKER + "\n<!-- pinned-downloads-set: a -->", "user": {"login": "github-actions[bot]"}}])
        self.sync(gh, data(a="OK"))
        self.sync(gh, data(a="OK"))
        self.assertEqual(len(gh.comments), 1)
        self.assertIn("nothing is broken now", gh.comments[0])
        self.assertIn("Nothing is broken any more", self.body(gh))
        self.assertFalse([w for w in gh.writes if "state" in (w[2] or {})])

    def test_nothing_broken_and_none_open_does_nothing(self):
        gh = FakeGitHub()
        self.assertIn("nothing to do", self.sync(gh, data(a="OK", b="UNCHECKED")))
        self.assertEqual(gh.writes, [])

    def test_a_failed_list_never_creates_blindly(self):
        gh = FakeGitHub(fail_list=True)
        with self.assertRaises(RuntimeError):
            self.sync(gh, data(a="BROKEN"))
        self.assertEqual(gh.writes, [])

    def test_paging(self):
        many = [{"number": n, "body": "x", "user": {"login": "u"}} for n in range(1, 151)]
        many[120]["body"] = pd.MARKER + "\n<!-- pinned-downloads-set: a -->"
        many[120]["user"]["login"] = "github-actions[bot]"
        gh = FakeGitHub(many)
        self.assertEqual(self.sync(gh, data(a="BROKEN")), "updated issue #121; the broken pins are the same")

    def test_more_open_issues_than_can_be_listed_never_creates_a_second_one(self):
        gh = FakeGitHub([{"number": n, "body": "x", "user": {"login": "u"}} for n in range(1, 5002)])
        with self.assertRaises(RuntimeError):
            self.sync(gh, data(a="BROKEN"))
        self.assertEqual(gh.writes, [])

    def test_server_text_is_made_harmless(self):
        d = data(**{"@github/copilot": "BROKEN"})
        d["results"][0]["args"] = ["`x` <!-- pinned-downloads --> | @octocat\n::error::y", "404"]
        gh = FakeGitHub()
        self.sync(gh, d)
        body = self.body(gh)
        self.assertIn("`@github/copilot`", body)
        self.assertIn("`'x' <!- - pinned-downloads - -> \\| @octocat ::error::y`", body)
        self.assertEqual(body.count("<!--"), 2, "only the marker and the hidden set")
        self.assertNotIn("\n::", body)
        self.assertEqual(pd.clean("a\x1b[31mb\u202ec" + "x" * 300)[:8], "a [31mb ")
        self.assertLessEqual(len(pd.clean("x" * 300)), 200)


class MainTest(unittest.TestCase):
    def test_exit_codes(self):
        out, repo, quiet = os.path.join(tempfile.mkdtemp(), "r.json"), Repo(), io.StringIO()
        try:
            with contextlib.redirect_stdout(quiet), contextlib.redirect_stderr(quiet):
                routes = {("HEAD", p.url): R(200, {}) for p in pd.read_pins(repo.root)[0]}
                self.assertEqual(pd.main(["--json", out], ctx(routes), repo.root), 0, "only that they answer, or unchecked")
                routes[("HEAD", "https://github.com/o/r/releases/download/v1/a.tar.gz")] = R(410, {})
                self.assertEqual(pd.main(["--json", out], ctx(routes), repo.root), 1)
                with open(out) as f:
                    self.assertEqual(json.load(f)["summary"]["BROKEN"], 1)
                self.assertEqual(pd.main(["--list"], ctx({}), repo.root), 0)
                with open(os.path.join(repo.root, pd.ALPINE), "w") as f:
                    f.write("enum class Nothing\n")
                fake = ctx({})
                self.assertEqual(pd.main([], fake, repo.root), 2)
                self.assertEqual(fake.fake.calls, [], "nothing is checked when a pin can't be read")
            self.assertIn("AlpineImage.kt:1: no `class AlpineImage(` declaration", quiet.getvalue())
        finally:
            repo.__exit__()


if __name__ == "__main__":
    unittest.main()
