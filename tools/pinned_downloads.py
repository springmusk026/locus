#!/usr/bin/env python3
"""Checks that every download Locus pins in its code still answers with the file the pin names
(.github/workflows/pinned-downloads.yml; docs/design/ci.md, "Pinned downloads").

Locus downloads models, the Alpine image and coding agents from fixed addresses and checks each file
against a SHA-256 (or SHA-512) written in the code. When upstream replaced or removed a file, users
found out first. The pins are read from the code itself, not from a list kept by hand:

- OnDeviceModels.kt: each `OnDeviceModel(` call's named arguments id, url, sizeBytes and sha256.
- gguf/catalog.json: each model's repo, file, revision, sizeBytes and sha256, at
  https://huggingface.co/{repo}/resolve/{revision}/{file} (HfFileRef.resolveUrl).
- AlpineImage.kt: the enum entries (url, sha256).
- AgentCatalog.kt: the `"url" to "sha"` pairs of each `download(` and `downloadAndroid(` call, and each `NpmPackage(name,
  version, integrity)` at NpmPackage.tarball's address. Legacy agents count too.

Kotlin is read with a small tokenizer that knows strings, templates and comments: `//` inside a URL is
not a comment, a commented-out entry is not a pin, and a declaration is not an entry. A missing or
non-literal field, a `$` template in an address, a Hugging Face revision that isn't a 40-hex commit, a
hash of the wrong length, a duplicate, or a source with no entries is a parse error (file, line,
reason; exit 2). So that a new kind of pin can't be missed, every src/main .kt and .json file is swept
for strings that are a 64- or 128-hex hash or a sha512- integrity, and for https strings with
/resolve/ or /releases/download/ or ending in an archive or model extension. Each must belong to a
parsed pin or be in ALLOWED (matched by exact text, so a changed URL rule fails here too), and an
ALLOWED entry that no longer matches is an error. The pins in tools/build-*.sh (the native builds) are
out of scope.

No pinned file is downloaded: the check sends HEAD and follows redirects by hand.
- OK: the file answers, and for Hugging Face the first hop's x-linked-etag (the Hub's SHA-256 of the
  file), x-linked-size and x-repo-commit equal the pin. Other hosts send no usable hash (S3 and Azure
  ETags aren't SHA-256) and the code has no size for them, so the pin is compared with the
  publisher's own record: the GitHub release asset's digest and size, npm's dist.integrity and
  dist.tarball, or the {url}.sha256 (.sha512) beside the file. That proves the publisher still lists
  the pinned hash, not that the bytes match. With no record it proves only that the file answers.
- BROKEN: 400, 401, 403, 404, 410 or 451 at any hop (unless rate limited); a hash, size or integrity
  that differs; or moved: a 301 or 308 anywhere, or a redirect to another path on the same host,
  even when the file still answers there.
- UNCHECKED: timeouts, connection errors, 408, 429, 5xx, a rate-limited 403, 405, 501, a record that
  can't be read, a redirect loop, or the 90-second budget running out. Never filed as broken.
Each pin is tried up to 3 times (5 s, then 15 s apart, or a Retry-After of up to 30 s), and a BROKEN
answer counts only when one repeat after a pause is BROKEN too (a 4th try when the 3rd was the first
BROKEN one). Newer upstream versions are notices: they never change the exit code.

    python3 -I tools/pinned_downloads.py [--list] [--markdown FILE] [--json FILE]
    python3 -I tools/pinned_downloads.py --issue results.json   # syncs the issue in $GITHUB_REPOSITORY

Exit 0 when nothing is broken (UNCHECKED alone is 0), 1 when something is, 2 when a pin can't be
parsed or the script itself failed.
"""

import argparse, base64, concurrent.futures, dataclasses, datetime, email.utils, json, os, re, sys, time
import urllib.error, urllib.parse, urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ONDEVICE = "core/ondevice/src/main/kotlin/dev/locus/core/ondevice/OnDeviceModels.kt"
CATALOG = "core/ondevice/src/main/resources/dev/locus/core/ondevice/gguf/catalog.json"
ALPINE = "core/linux/src/main/kotlin/dev/locus/core/linux/AlpineImage.kt"
AGENTS = "core/data/src/main/kotlin/dev/locus/core/data/acp/AgentCatalog.kt"
ALLOWED = [  # (file, exact text of the string literal, why it isn't a pin)
    ("core/testing/src/main/kotlin/dev/locus/core/testing/FakeUpdates.kt",
     "0fc4ab07aa5522dfabac92d818fd5cf075ead96da4e2b40a757ac80541490e1b", "a test release-signing key, not a download"),
    (AGENTS, "https://registry.npmjs.org/$name/-/${name.substringAfterLast('/')}-$version.tgz",
     "NpmPackage.tarball, the rule npm_tarball() copies: change both together"),
    ("core/ondevice/src/main/kotlin/dev/locus/core/ondevice/gguf/HfHub.kt",
     "https://${HfHub.HOST}/$repo/resolve/${HfHub.encode(revision)}/${HfHub.encodePath(path)}",
     "HfFileRef.resolveUrl, the rule hf_url() copies for catalog.json: change both together"),
]
UA, MARKER, API = "Locus-pinned-downloads/1", "<!-- pinned-downloads -->", "https://api.github.com"
TIMEOUT, BUDGET, WORKERS, RECORD_LIMIT, SPACING = 15, 90, 6, 1 << 20, (5, 15)
DEAD, REDIRECT, HEX = {400, 401, 403, 404, 410, 451}, {301, 302, 303, 307, 308}, {64: "sha256", 128: "sha512"}
ARCHIVE = r"\.(tar\.gz|tgz|tar\.xz|txz|tar\.zst|tar|gz|xz|zst|bz2|zip|7z|gguf|litertlm|tflite|task|onnx|safetensors|bin|apk|deb|rpm|jar|whl)$"
LEX = re.compile(r"""(?P<ws>\s+)|(?P<line>//[^\n]*)|(?P<block>/\*)|(?P<str>"(?:"")?)|(?P<char>'(?:\\u[0-9a-fA-F]{4}|\\.|[^'\\\n])')|"""
                 r"(?P<num>0[xXbB][0-9a-fA-F_]+[uUL]*|\d[\d_]*(?:\.\d[\d_]*)?(?:[eE][+-]?\d+)?[fFdDuUL]*)|"
                 r"(?P<id>[A-Za-z_]\w*|`[^`\n]+`)|(?P<op>->|::|\?\.|\S)")


class ParseError(Exception):
    pass


@dataclasses.dataclass
class Tok:
    kind: str  # str, char, num, id, op
    text: str  # a string's text between its quotes, as written
    line: int
    tmpl: bool = False  # a string with a $ template

    @property
    def value(self):
        esc = {"n": "\n", "t": "\t", "r": "\r", "b": "\b"}
        return self.text if self.tmpl else re.sub(r"\\(u[0-9a-fA-F]{4}|.)", lambda m: chr(int(m[1][1:], 16)) if len(m[1]) == 5
                                                   else esc.get(m[1], m[1]), self.text)


@dataclasses.dataclass
class Pin:
    id: str
    url: str
    digest: str  # lowercase hex
    algo: str
    file: str
    line: int
    size: int = None
    literals: tuple = ()  # the string literals in the source that this pin accounts for
    integrity: str = None
    version: str = None


# ---- Reading the code ------------------------------------------------------------------------------

def _string(s, i):
    """(end, has a template) of the string literal that starts at s[i]."""
    q = '"""' if s.startswith('"""', i) else '"'
    j, tmpl = i + len(q), False
    while j < len(s):
        if s.startswith(q, j):
            return j + len(q) + (len(s[j + 3:]) - len(s[j + 3:].lstrip('"')) if len(q) == 3 else 0), tmpl
        if q == '"' and s[j] in "\\\n":
            if s[j] == "\n":
                break
            j += 1
        elif s[j] == "$" and re.match(r"[{A-Za-z_]", s[j + 1:j + 2]):
            tmpl = True
            if s[j + 1] == "{":
                j = tokenize(s, j + 1, nested=True) - 1
        j += 1
    raise ParseError(s.count("\n", 0, i) + 1, "unterminated string")


def tokenize(s, i=0, nested=False):
    """Kotlin tokens without comments; nested: the index after the `}` that closes s[i] (a ${ template)."""
    toks, line, depth = [], s.count("\n", 0, i) + 1, 0
    while i < len(s):
        m = LEX.match(s, i)
        kind, j = m.lastgroup, m.end()
        if kind == "block":  # block comments nest in Kotlin
            d = 1
            while d:
                k = min((x for x in (s.find("/*", j), s.find("*/", j)) if x >= 0), default=-1)
                if k < 0:
                    raise ParseError(line, "unterminated comment")
                d, j = d + (1 if s.startswith("/*", k) else -1), k + 2
        elif kind == "str":
            j, tmpl = _string(s, i)
            q = 3 if s.startswith('"""', i) else 1
            toks.append(Tok("str", s[i + q:j - q], line, tmpl))
        elif kind not in ("ws", "line"):
            toks.append(Tok(kind, m.group(), line))
            if nested and m.group() in "{}":
                depth += 1 if m.group() == "{" else -1
                if depth == 0:
                    return j
        line, i = line + s.count("\n", i, j), j
    if nested:
        raise ParseError(line, "unterminated ${ template")
    return toks


def _args(toks, k):
    """([(name or None, value tokens, line)], index of `)`) for the call whose `(` is toks[k]."""
    args, cur, depth = [], [], 0
    for j in range(k, len(toks)):
        t = toks[j].text if toks[j].kind == "op" else None
        depth += (t in ("(", "[", "{")) - (t in (")", "]", "}"))
        if depth == 1 and t == "(" and j == k:
            continue
        if depth == 0 or depth == 1 and t == ",":
            if cur:
                named = len(cur) > 2 and cur[0].kind == "id" and cur[1].text == "="
                args.append((cur[0].text if named else None, cur[2:] if named else cur, cur[0].line))
            cur = []
            if depth == 0:
                return args, j
        else:
            cur.append(toks[j])
    raise ParseError(toks[k].line, "unclosed (")


def _calls(toks, name):
    """Indices of `name(` calls; declarations (class, fun, constructor) aren't calls."""
    return [k for k in range(1, len(toks) - 1) if toks[k].kind == "id" and toks[k].text == name and toks[k + 1].text == "("
            and toks[k - 1].text not in ("class", "fun", "constructor", "interface", "object")]


def _params(toks, kw, name):
    """Parameter names of the declaration `kw name(…)`."""
    for k in range(len(toks) - 2):
        if toks[k].text == kw and toks[k + 1].text == name and toks[k + 2].text == "(":
            # A piece without `:` is the tail of a generic type split at its comma (`Pair<String, String>`).
            return [next(v[i - 1].text for i in range(1, len(v)) if v[i].text == ":") for _, v, _ in _args(toks, k + 2)[0]
                    if any(t.text == ":" for t in v)]
    raise ParseError(1, f"no `{kw} {name}(` declaration")


def _fields(toks, k, params):
    """{parameter: (value tokens, line)} of the call whose `(` is toks[k]; positional arguments by params."""
    out, args = {}, _args(toks, k)[0]
    for n, (name, value, line) in enumerate(args):
        if name is None and (n >= len(params) or any(a[0] for a in args[:n])):
            raise ParseError(line, f"positional argument {n + 1} can't be matched to a parameter")
        out[name or params[n]] = (value, line)
    return out


def _lit(fields, name, line, num=False):
    if name not in fields:
        raise ParseError(line, f"no {name}")
    v, line = fields[name]
    if len(v) == 1 and v[0].kind == ("num" if num else "str"):
        if v[0].tmpl:
            raise ParseError(line, f"{name} has a $ template, so it isn't a fixed address or value")
        return int(v[0].text.replace("_", "").rstrip("uUL"), 0) if num else v[0].value
    raise ParseError(line, f"{name} isn't a {'number' if num else 'string'} literal")


def hf_url(repo, revision, file):
    return f"https://huggingface.co/{repo}/resolve/{urllib.parse.quote(revision, safe='')}/{urllib.parse.quote(file, safe='/')}"


def npm_tarball(name, version):
    return f"https://registry.npmjs.org/{name}/-/{name.rsplit('/', 1)[-1]}-{version}.tgz"


def _pin(id, url, digest, file, line, size=None, literal=None, integrity=None, version=None, bits=None):
    if not re.fullmatch(r"[0-9a-f]{64}|[0-9a-f]{128}", digest or "") or bits and len(digest) != bits // 4:
        raise ParseError(line, f"{id}: hash {digest!r} isn't {bits // 4 if bits else '64 or 128'} lowercase hex digits")
    if not re.fullmatch(r"https://[^\s$]+", url or ""):
        raise ParseError(line, f"{id}: address {url!r} isn't a fixed https address")
    m = re.fullmatch(r"https://huggingface\.co/[^/]+/[^/]+/resolve/([^/]+)/.+", url)
    if m and not re.fullmatch(r"[0-9a-f]{40}", m[1]):
        raise ParseError(line, f"{id}: Hugging Face revision {m[1]!r} isn't a 40-hex commit")
    if size is not None and (type(size) is not int or size <= 0):
        raise ParseError(line, f"{id}: size {size!r} isn't a positive number")
    return Pin(id, url, digest, HEX[len(digest)], file, line, size, (url, literal or integrity or digest), integrity, version)


def _pairs(rel, toks, k, params):
    """The `"url" to "sha"` pairs of the download call at toks[k]."""
    f, line = _fields(toks, k + 1, params), toks[k].line
    agent, pairs = _lit(f, "id", line), [(n, v, ln) for n, (v, ln) in f.items() if len(v) == 3 and v[1].text == "to"]
    if not pairs:
        raise ParseError(line, f'{toks[k].text}( with no "url" to "sha" pair')
    for n, v, ln in pairs:
        if any(t.kind != "str" or t.tmpl for t in (v[0], v[2])):
            raise ParseError(ln, f"{agent} {n} isn't a pair of plain string literals")
    return [_pin(f"{agent}-{n}", v[0].value, v[2].value.lower(), rel, ln, literal=v[2].value) for n, v, ln in pairs]


def _kotlin_pins(rel, toks):
    pins = []
    if rel == ONDEVICE:
        for k in _calls(toks, "OnDeviceModel"):
            f, line = _fields(toks, k + 1, []), toks[k].line
            pins.append(_pin(_lit(f, "id", line), _lit(f, "url", line), _lit(f, "sha256", line), rel, line,
                             _lit(f, "sizeBytes", line, num=True), bits=256))
    elif rel == ALPINE:
        params = _params(toks, "class", "AlpineImage")
        k = next(i for i in range(len(toks)) if toks[i].text == "AlpineImage")
        k = next(i for i in range(_args(toks, k + 1)[1], len(toks)) if toks[i].text == "{") + 1
        while toks[k].text not in (";", "}"):
            name, line = toks[k].text, toks[k].line
            if toks[k].kind != "id" or toks[k + 1].text != "(":
                raise ParseError(line, f"enum entry {name} has no (url, sha256)")
            f = _fields(toks, k + 1, params)
            pins.append(_pin("alpine-" + name.lower().replace("_", "-"), _lit(f, "url", line), _lit(f, "sha256", line), rel, line, bits=256))
            k = _args(toks, k + 1)[1] + 1
            k += toks[k].text == ","
    elif rel == AGENTS:
        # downloadAndroid: a vendor's build for Android itself.
        for name in ("download", "downloadAndroid"):
            for k in _calls(toks, name):
                pins += _pairs(rel, toks, k, _params(toks, "fun", name))
        params = _params(toks, "class", "NpmPackage")
        for k in _calls(toks, "NpmPackage"):
            f, line = _fields(toks, k + 1, params), toks[k].line
            name, version, integrity = (_lit(f, x, line) for x in ("name", "version", "integrity"))
            m = re.fullmatch(r"sha512-([A-Za-z0-9+/]{86}==)", integrity)
            if not m or not re.fullmatch(r"(@[\w.-]+/)?[\w.-]+", name) or not re.fullmatch(r"[\w.+-]+", version):
                raise ParseError(line, f"NpmPackage {name!r} {version!r}: the name, version or sha512 integrity isn't valid")
            pins.append(_pin(name, npm_tarball(name, version), base64.b64decode(m[1]).hex(), rel, line, integrity=integrity, version=version))
    return pins


def _catalog_pins(rel, text):
    pins, m, dec = [], re.search(r'"models"\s*:\s*\[', text), json.JSONDecoder()
    if not m:
        raise ParseError(1, 'no "models" list')
    i = m.end()
    while True:
        i += len(text[i:]) - len(text[i:].lstrip(" \t\r\n,"))
        if i >= len(text) or text[i] == "]":
            return pins
        line = text.count("\n", 0, i) + 1
        e, i = dec.raw_decode(text, i)
        if not isinstance(e, dict) or not all(isinstance(e.get(k), str) for k in ("id", "repo", "file", "revision", "sha256")):
            raise ParseError(line, "an entry without id, repo, file, revision and sha256 strings")
        if not re.fullmatch(r"[0-9a-f]{40}", e["revision"]):
            raise ParseError(line, f"{e['id']}: revision {e['revision']!r} isn't a 40-hex commit")
        pins.append(_pin(e["id"], hf_url(e["repo"], e["revision"], e["file"]), e["sha256"], rel, line, e.get("sizeBytes") or "missing", bits=256))


def _strings(rel, text):
    if rel.endswith(".json"):
        return [Tok("str", json.loads(m[0]), text.count("\n", 0, m.start()) + 1) for m in re.finditer(r'"(?:[^"\\\n]|\\.)*"', text)]
    return [t for t in tokenize(text) if t.kind == "str"]


def read_pins(root=ROOT):
    """(pins, errors): every pin in the code, and each 'file:line: reason' that stops the check."""
    pins, errors, swept = [], [], {}
    for rel in (ONDEVICE, CATALOG, ALPINE, AGENTS):
        try:
            with open(os.path.join(root, rel), encoding="utf-8") as f:
                text = f.read()
            found = _catalog_pins(rel, text) if rel.endswith(".json") else _kotlin_pins(rel, tokenize(text))
            if not found:
                raise ParseError(1, "no entries found")
            pins += found
        except ParseError as e:
            errors.append(f"{rel}:{e.args[0]}: {e.args[1]}")
        except (OSError, ValueError, StopIteration, IndexError) as e:
            errors.append(f"{rel}:1: can't be read: {type(e).__name__} {e}")
    failed = {e.split(":")[0] for e in errors}  # the sweep would only repeat these files' errors
    seen = {}
    for p in pins:
        for key in (p.id, p.url):
            if key in seen:
                errors.append(f"{p.file}:{p.line}: duplicate {key} (also {seen[key]})")
            seen[key] = f"{p.file}:{p.line}"
    for dirpath, dirs, files in os.walk(root):
        dirs[:] = sorted(d for d in dirs if d not in ("build", ".git", ".gradle", "node_modules"))
        rel_dir = os.path.relpath(dirpath, root).replace(os.sep, "/")
        for rel in (f"{rel_dir}/{f}" for f in sorted(files) if f.endswith((".kt", ".json")) and "/src/main/" in f"/{rel_dir}/"):
            with open(os.path.join(root, rel), encoding="utf-8", errors="replace") as f:
                text = f.read()
            if not re.search(r"https://|sha512-|[0-9a-fA-F]{64}", text):
                continue
            try:
                swept[rel] = _strings(rel, text)
            except (ParseError, ValueError) as e:
                errors.append(f"{rel}:1: can't be read: {e}")
                continue
            known = {x for p in pins if p.file == rel for x in p.literals} | {t for f, t, _ in ALLOWED if f == rel}
            for t in swept[rel]:
                v = t.text if t.tmpl else t.value
                if rel not in failed and v not in known and (re.fullmatch(r"[0-9a-fA-F]{64}|[0-9a-fA-F]{128}|sha512-[A-Za-z0-9+/]{86}==", v) or v.startswith("https://")
                                       and re.search(r"/resolve/|/releases/download/|" + ARCHIVE, v.split("?")[0])):
                    errors.append(f"{rel}:{t.line}: {v[:90]!r} looks like a pinned download but no rule reads it")
    for f, t, why in ALLOWED:
        if not any((s.text if s.tmpl else s.value) == t for s in swept.get(f, [])):
            errors.append(f"{f}:1: the allowed literal {t[:60]!r} ({why}) is no longer there: update ALLOWED")
    return pins, errors


# ---- HTTP --------------------------------------------------------------------------------------------

@dataclasses.dataclass
class Response:
    status: int
    headers: dict  # lowercase names
    body: bytes = b""


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def urllib_http(method, url, headers, body=None, timeout=TIMEOUT, limit=0):
    """One request, no redirect followed, at most limit + 1 bytes of the body read."""
    try:
        resp = urllib.request.build_opener(_NoRedirect).open(urllib.request.Request(url, body, headers, method=method), timeout=timeout)
    except urllib.error.HTTPError as e:
        resp = e
    with resp:
        return Response(resp.code, {k.lower(): v for k, v in resp.headers.items()}, resp.read(limit + 1) if limit and method != "HEAD" else b"")


class Ctx:
    """Every request goes through http; sleep, clock (monotonic) and wall (epoch seconds) are injectable."""

    def __init__(self, http=urllib_http, sleep=time.sleep, clock=time.monotonic, wall=time.time, env=os.environ):
        self.http, self.sleep, self.clock, self.wall = http, sleep, clock, wall
        self.token, self.deadline = env.get("GH_TOKEN") or env.get("GITHUB_TOKEN"), clock() + BUDGET

    def request(self, method, url, headers=None, body=None, limit=0):
        u = urllib.parse.urlsplit(url)
        if u.scheme != "https":
            raise ValueError(f"not an https address: {url}")
        h = {"User-Agent": UA, **(headers or {}), **({"Content-Type": "application/json"} if body is not None else {})}
        if self.token and u.hostname == "api.github.com":  # decided per request, so never sent on a redirect elsewhere
            h["Authorization"] = f"Bearer {self.token}"
        return self.http(method, url, h, body, TIMEOUT, limit)

    def get(self, url, accept="application/json"):
        """A small record: GET, at most RECORD_LIMIT bytes, redirects followed."""
        for _ in range(5):
            r = self.request("GET", url, {"Accept": accept}, limit=RECORD_LIMIT)
            if r.status not in REDIRECT or not r.headers.get("location"):
                if len(r.body) > RECORD_LIMIT:
                    raise ValueError(f"{short(url)} is larger than {RECORD_LIMIT} bytes")
                return r
            url = urllib.parse.urljoin(url, r.headers["location"])
        raise ValueError(f"too many redirects from {short(url)}")


def _limited(r):
    h = r.headers
    return r.status == 429 or r.status == 403 and bool("retry-after" in h or h.get("x-ratelimit-remaining") == "0"
                                                        or re.search(r"\br=0\b", h.get("ratelimit", "")))


def _json(ctx, url, accept="application/json"):
    r = ctx.get(url, accept)
    if r.status != 200:
        raise ValueError(f"{short(url)} answered {r.status}")
    return r.body.decode("utf-8", "replace") if accept.startswith("text") else json.loads(r.body)


# ---- Checking ------------------------------------------------------------------------------------------

@dataclasses.dataclass
class Result:
    pin: Pin
    result: str  # OK, BROKEN, UNCHECKED
    template: str  # our text, {} for each of args (values from servers, sanitised when shown)
    args: list
    extra: dict = dataclasses.field(default_factory=dict)
    wait: float = None

    @property
    def proof(self):
        return render(self.template, self.args, clean)


def clean(v, n=200):
    s = re.sub(r"[\x00-\x1f\x7f-\x9f\u200b-\u200f\u2028-\u202e\u2066-\u2069]+", " ", str(v)).strip()
    return s if len(s) <= n else s[:n - 1] + "…"


def md_code(v):
    return "`" + clean(v).replace("`", "'").replace("|", "\\|").replace("<!--", "<!- -").replace("-->", "- ->") + "`"


def render(template, args, fmt):
    parts = template.split("{}")
    return "".join(p + (fmt(args[i]) if i < len(args) else "") for i, p in enumerate(parts))


def short(url):
    u = urllib.parse.urlsplit(url)
    segs = [s for s in u.path.split("/") if s]
    return u.netloc + "/" + ("/".join(segs) if len(segs) <= 2 else f"{segs[0]}/…/{segs[-1]}")


def _res(pin, result, template, *args, **extra):
    return Result(pin, result, template, list(args), extra)


def _hops(ctx, url):
    """HEAD url, then each redirect by hand: ([(url, response)], [(status, new address)] of the hops that move it)."""
    hops, moved = [], []
    while len(hops) < 10:
        if any(u == url for u, _ in hops):
            raise ValueError(f"redirect loop at {short(url)}")
        r = ctx.request("HEAD", url)
        hops.append((url, r))
        if r.status not in REDIRECT:
            return hops, moved
        if not r.headers.get("location"):
            raise ValueError(f"{r.status} without a Location")
        nxt = urllib.parse.urljoin(url, r.headers["location"])
        a, b = urllib.parse.urlsplit(url), urllib.parse.urlsplit(nxt)
        # The Hub serves small files through a 307 to its own /api/resolve-cache/: that isn't a rename.
        if r.status in (301, 308) or a.netloc == b.netloc and a.path != b.path and not b.path.startswith("/api/resolve-cache/"):
            moved.append((r.status, nxt))
        url = nxt
    raise ValueError("more than 10 redirects")


def _record(ctx, url, accept="application/json"):
    """A publisher's record: its body, or None when it doesn't exist. Anything else raises."""
    r = ctx.get(url, accept)
    if r.status in (403, 404, 410) and not _limited(r):
        return None
    if r.status != 200:
        raise ValueError(f"{short(url)} answered {r.status}")
    return r.body


def _compare(ctx, pin, hops, last):
    host, s, x = urllib.parse.urlsplit(pin.url).hostname, last.status, {"last_modified": last.headers.get("last-modified")}
    answers = lambda why, *a: _res(pin, "OK", f"the file answers (HEAD {s}); {why}, so this proves only that it answers", *a, **x)  # noqa: E731
    if host == "huggingface.co":
        h = next((r.headers for _, r in hops if "x-linked-etag" in r.headers or "x-repo-commit" in r.headers), {})
        etag, size, commit = h.get("x-linked-etag", "").removeprefix("W/").strip('"').lower(), h.get("x-linked-size"), h.get("x-repo-commit")
        rev = re.search(r"/resolve/([^/]+)/", pin.url)[1]
        if not (etag and size and commit):
            return _res(pin, "UNCHECKED", "the file answers, but the Hub sent no x-linked-etag, x-linked-size and x-repo-commit, so nothing was compared")
        if etag != pin.digest or size != str(pin.size):
            return _res(pin, "BROKEN", "changed: the Hub's record of this file (x-linked-etag {}, x-linked-size {}, commit {}) differs from "
                        "the pin (SHA-256 {}, {} bytes)", etag, size, commit, pin.digest, pin.size)
        if re.fullmatch(r"[0-9a-f]{40}", rev) and commit != rev:
            return _res(pin, "BROKEN", "the Hub answered with commit {} for the pinned revision {}", commit, rev)
        return _res(pin, "OK", "the Hub's record of this file at commit {} (x-linked-etag, x-linked-size) equals the pinned SHA-256 and "
                    "size; that etag is the Hub's own SHA-256 of the file, whose bytes were not read here", commit, **x)
    m = re.fullmatch(r"https://github\.com/([^/]+/[^/]+)/releases/download/([^/]+)/([^/?]+)", pin.url)
    if m:
        tag, name = urllib.parse.unquote(m[2]), urllib.parse.unquote(m[3])
        body = _record(ctx, f"{API}/repos/{m[1]}/releases/tags/{urllib.parse.quote(tag, safe='')}")
        asset = body and next((a for a in json.loads(body).get("assets") or [] if isinstance(a, dict) and a.get("name") == name), None)
        if not asset:
            return answers("GitHub has no asset record {} in release {}", name, tag)
        x["updated_at"] = asset.get("updated_at")
        digest, size, length = str(asset.get("digest") or ""), asset.get("size"), last.headers.get("content-length", "")
        if type(size) is int and length.isdigit() and int(length) != size:
            return _res(pin, "BROKEN", "changed: the file is {} bytes (Content-Length) but GitHub's asset record says {}", length, size)
        if not digest.startswith(pin.algo + ":"):
            return answers(f"GitHub's asset record has no {pin.algo} digest")
        if digest.split(":", 1)[1].lower() != pin.digest:
            return _res(pin, "BROKEN", "changed: GitHub's asset record gives digest {}, the pin is {}", digest, pin.digest)
        return _res(pin, "OK", "the file answers, and GitHub's record of release asset {} ({}, {} bytes, as its Content-Length) matches "
                    "the pin; the file's own bytes were not read", name, digest[:20] + "…", size, **x)
    if host == "registry.npmjs.org" and pin.version:
        spec = f"{pin.id}@{pin.version}"
        body = _record(ctx, f"https://registry.npmjs.org/{pin.id}/{pin.version}")
        if body is None:
            return answers("the registry has no record for {}", spec)
        doc = json.loads(body)
        dist, x["deprecated"] = doc.get("dist") or {}, doc.get("deprecated")
        if dist.get("tarball") and dist["tarball"] != pin.url:
            return _res(pin, "BROKEN", "the registry's dist.tarball for {} is {}, not the pinned address", spec, dist["tarball"])
        if not dist.get("integrity"):
            return answers("the registry's record has no dist.integrity")
        if dist["integrity"] != pin.integrity:
            return _res(pin, "BROKEN", "changed: npm's dist.integrity for {} is {}, the pin is {}", spec, dist["integrity"], pin.integrity)
        return _res(pin, "OK", "the tarball answers, and npm's record for {} (dist.integrity, dist.tarball) matches the pin; "
                    "the tarball's own bytes were not read", spec, **x)
    record = f"{pin.url}.{pin.algo}"
    body = _record(ctx, record, "text/plain")
    if body is None:
        return answers("there is no {} beside it to compare with", short(record))
    words = body.decode("utf-8", "replace").split()
    if not words or not re.fullmatch(r"[0-9a-fA-F]{%d}" % len(pin.digest), words[0]):
        raise ValueError(f"{short(record)} doesn't start with a {pin.algo}")
    if words[0].lower() != pin.digest:
        return _res(pin, "BROKEN", "changed: the publisher's {} gives {}, the pin is {}", short(record), words[0], pin.digest)
    return _res(pin, "OK", "the file answers, and the publisher's {} lists the pinned hash; the file's own bytes were not read", short(record), **x)


def _attempt(ctx, pin):
    try:
        hops, moved = _hops(ctx, pin.url)
    except Exception as e:  # noqa: BLE001 - timeouts, DNS, TLS, a refused redirect, a loop
        return _res(pin, "UNCHECKED", "HEAD failed: {}", f"{type(e).__name__}: {e}")
    url, last = hops[-1]
    s, where = last.status, "" if len(hops) == 1 else f" after {len(hops) - 1} redirect(s)"
    if _limited(last) or s not in DEAD and not 200 <= s < 300:  # 408, 429, 5xx, 405, 501…
        r = _res(pin, "UNCHECKED", "HEAD {} answered {}" + where + (", rate limited" if _limited(last) else "") + ", so nothing was checked", short(url), s)
        ra = last.headers.get("retry-after", "")
        r.wait = min(int(ra), 30) if ra.isdigit() else None
        return r
    if s in DEAD:
        return _res(pin, "BROKEN", "gone: HEAD {} answered {}" + where, short(url), s)
    if moved:
        return _res(pin, "BROKEN", "moved: the pinned address redirects ({}) to {}; the file still answers there (HEAD {}), "
                    "but the pin should name the new address", moved[0][0], moved[0][1], s)
    try:
        return _compare(ctx, pin, hops, last)
    except Exception as e:  # noqa: BLE001 - the record, not the file
        return _res(pin, "UNCHECKED", "the file answers, but the publisher's checksum record couldn't be read ({}), so nothing was compared",
                    f"{type(e).__name__}: {e}")


def check_pin(ctx, pin):
    """Up to 3 tries, and a 4th to confirm a broken answer; a broken one counts only when the next try is broken too."""
    r = prev = None
    for n in range(4):
        delay = 0 if r is None else r.wait if r.wait is not None else SPACING[min(n - 1, 1)]
        if ctx.clock() + delay >= ctx.deadline:
            return _res(pin, "UNCHECKED", f"the {BUDGET}-second time budget ran out" + ("; the last answer: {}" if r else ""), *([r.proof] if r else []))
        if delay:
            ctx.sleep(delay)
        r = _attempt(ctx, pin)
        if r.result == "OK" or r.result == "BROKEN" and prev and prev.result == "BROKEN" or r.result == "UNCHECKED" and n >= 2:
            return r
        prev = r
    return _res(pin, "UNCHECKED", "one answer said {}, and the repeat didn't confirm it", r.proof)


def check_all(ctx, pins):
    with concurrent.futures.ThreadPoolExecutor(WORKERS) as pool:
        return list(pool.map(lambda p: check_pin(ctx, p), pins))


# ---- Newer upstream (notices only) ----------------------------------------------------------------

def _ver(s):
    m = re.match(r"v?(\d+(?:\.\d+)*)", str(s or "").strip())
    return tuple(int(x) for x in m[1].split(".")) if m else None


def newer(latest, pinned):
    """True when latest is a higher version than pinned, False when not, None when either can't be read."""
    a, b = _ver(latest), _ver(pinned)
    if a is None or b is None:
        return None
    n = max(len(a), len(b))
    return a + (0,) * (n - len(a)) > b + (0,) * (n - len(b))


def _age_days(ctx, group):
    ages = []
    for v in (r.extra.get("updated_at") or r.extra.get("last_modified") for r in group):
        try:
            t = datetime.datetime.fromisoformat(v.replace("Z", "+00:00")) if "T" in v else email.utils.parsedate_to_datetime(v)
            ages.append((ctx.wall() - t.timestamp()) / 86400)
        except (AttributeError, TypeError, ValueError):
            pass
    return max(ages) if ages else None


def _latest(ctx, kind, key, pin):
    """(newest version, pinned version, what says so, extra text)."""
    if kind == "github":
        return _json(ctx, f"{API}/repos/{key}/releases/latest")["tag_name"], re.search(r"/download/([^/]+)/", pin.url)[1], f"GitHub's latest release of {key}", ""
    if kind == "npm":
        return _json(ctx, f"https://registry.npmjs.org/-/package/{pin.id}/dist-tags")["latest"], pin.version, f"npm's latest {pin.id}", ""
    if kind == "kiro":
        latest = _json(ctx, "https://prod.download.cli.kiro.dev/stable/latest/manifest.json")["version"]
        return latest, re.search(r"/stable/([^/]+)/", pin.url)[1], "Kiro's stable manifest's version", ""
    if kind == "antigravity":
        latest = _json(ctx, "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json")["version"]
        return latest, re.search(r"/antigravity-cli/([\d.]+)-", pin.url)[1], "Google's Android manifest's version", ""
    branch, ver, arch = re.search(r"/alpine/([^/]+)/releases/[^/]+/alpine-minirootfs-([\d.]+)-([^/]+)\.tar\.gz$", pin.url).groups()
    for entry in re.split(r"(?m)^-", _json(ctx, f"https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/{arch}/latest-releases.yaml", "text/plain")):
        f = dict(re.findall(r"(?m)^\s+(\w+):\s*(\S+)\s*$", entry))
        if f.get("flavor") == "alpine-minirootfs":
            return f["version"], ver, "Alpine's latest-stable minirootfs", "" if f.get("branch") == branch else f", on a new branch ({f.get('branch')})"
    raise ValueError("latest-releases.yaml has no alpine-minirootfs entry")


def _notice(ctx, kind, key, group):
    ids = [r.pin.id for r in group]
    pin, head = group[0].pin, ", ".join("{}" for _ in ids) + ": "
    note = lambda text, *a: {"kind": "note", "template": head + text, "args": ids + list(a)}  # noqa: E731
    news = lambda text, *a: {"kind": "notice", "template": head + text, "args": ids + list(a)}  # noqa: E731
    if ctx.clock() >= ctx.deadline:
        return note("not looked up: the time budget ran out")
    if kind == "unknown":
        return note("no rule for its newest version ({})", key)
    try:
        if kind == "hf":
            repo, file = re.fullmatch(r"https://huggingface\.co/([^/]+/[^/]+)/resolve/[^/]+/(.+)", pin.url).groups()
            r = ctx.request("HEAD", f"https://huggingface.co/{repo}/resolve/main/{file}")
            etag = r.headers.get("x-linked-etag", "").removeprefix("W/").strip('"').lower()
            if r.status in DEAD and not _limited(r):
                return news("main no longer has this file (HEAD {})", r.status)
            if not etag:
                return note("couldn't tell what main serves (HEAD {}, no x-linked-etag)", r.status)
            return None if etag == pin.digest else news("main now serves a different file: SHA-256 {}, {} bytes, commit {}",
                                                        etag, r.headers.get("x-linked-size"), r.headers.get("x-repo-commit"))
        latest, pinned, source, more = _latest(ctx, kind, key, pin)
        dep = next((r.extra["deprecated"] for r in group if r.extra.get("deprecated")), None)
        dep_text, dep_args = (" npm marks the pinned version deprecated: {}", [dep]) if dep else ("", [])
        is_newer = newer(latest, pinned)
        if is_newer is None:
            return note("couldn't compare the versions {} and {}", latest, pinned)
        if not is_newer:
            return news(dep_text.strip(), *dep_args) if dep else None
        age = _age_days(ctx, group)
        far = _ver(latest)[0] > _ver(pinned)[0] or age is not None and age > 60
        text = ("far behind: " if far else "") + source + " is {}" + more + ", Locus pins {}"
        return news(text + (f" (the pinned file is {int(age)} days old)" if far and age is not None else "") + "." + dep_text, latest, pinned, *dep_args)
    except Exception as e:  # noqa: BLE001 - a failure to look is just a note
        return note("couldn't look for a newer version ({})", f"{type(e).__name__}: {e}")


def _group(pin):
    u = urllib.parse.urlsplit(pin.url)
    if u.hostname in ("huggingface.co", "registry.npmjs.org"):
        return ("hf" if u.hostname == "huggingface.co" else "npm"), pin.id
    if u.hostname == "github.com" and "/releases/download/" in u.path:
        return "github", "/".join(u.path.split("/")[1:3])
    if u.hostname == "dl-cdn.alpinelinux.org" and "/alpine-minirootfs-" in u.path:
        return "alpine", "alpine"
    if u.hostname == "storage.googleapis.com" and u.path.startswith("/antigravity-public/antigravity-cli/"):
        return "antigravity", "antigravity"
    return ("kiro", "kiro") if u.hostname == "prod.download.cli.kiro.dev" else ("unknown", u.hostname)


def find_notices(ctx, results):
    groups = {}
    for r in results:  # two CPUs of one release share one notice
        groups.setdefault(_group(r.pin), []).append(r)
    with concurrent.futures.ThreadPoolExecutor(WORKERS) as pool:
        return [n for n in pool.map(lambda kv: _notice(ctx, *kv[0], kv[1]), groups.items()) if n]


# ---- Reports and the issue --------------------------------------------------------------------------

def to_data(ctx, results, notices):
    return {"checked": datetime.datetime.fromtimestamp(ctx.wall(), datetime.timezone.utc).strftime("%Y-%m-%d %H:%M UTC"),
            "results": [{"id": r.pin.id, "url": r.pin.url, "file": r.pin.file, "line": r.pin.line, "result": r.result,
                         "template": r.template, "args": [str(a) for a in r.args], "proof": r.proof} for r in results],
            "notices": [{**n, "args": [str(a) for a in n["args"]], "text": render(n["template"], n["args"], clean)} for n in notices],
            "summary": {k: sum(r.result == k for r in results) for k in ("OK", "BROKEN", "UNCHECKED")}}


def _summary(data):
    c = data["summary"]
    return f"{len(data['results'])} pins: {c['OK']} OK, {c['BROKEN']} BROKEN, {c['UNCHECKED']} UNCHECKED."


def text_report(data):
    w = max(len(clean(r["id"], 40)) for r in data["results"])
    out = [f"{r['result']:<9} {clean(r['id'], 40):<{w}}  {clean(short(r['url']), 80)}  {render(r['template'], r['args'], clean)}" for r in data["results"]]
    out += ["", "Notices:"] + [f"- {n['kind']}: {render(n['template'], n['args'], clean)}" for n in data["notices"]] if data["notices"] else []
    return "\n".join(out + ["", _summary(data)])


def _md_rows(rows, label=None):
    where = lambda r: f" ({md_code(r['file'] + ':' + str(r['line']))})" if r.get("file") else ""  # noqa: E731
    return [f"| {label or r['result']} | {md_code(r['id'])}{where(r)} | {md_code(short(r['url']))} | "
            f"{render(r['template'].replace('|', '/'), r['args'], md_code)} |" for r in rows]


def markdown_report(data):
    out = ["## Pinned downloads", "", f"Checked {data['checked']}. {_summary(data)}", "", "| Result | Pin | Address | Proof |", "|---|---|---|---|"]
    out += _md_rows(data["results"])
    out += ["", "### Newer upstream", ""] + [f"- {n['kind']}: {render(n['template'], n['args'], md_code)}" for n in data["notices"]] if data["notices"] else []
    return "\n".join(out) + "\n"


def _api(ctx, method, path, body=None):
    r = ctx.request(method, API + path, {"Accept": "application/vnd.github+json", "X-GitHub-Api-Version": "2022-11-28"},
                    None if body is None else json.dumps(body).encode(), limit=32 << 20)
    if not 200 <= r.status < 300:
        raise RuntimeError(f"{method} {path} answered {r.status}")
    return json.loads(r.body) if r.body else None


def sync_issue(ctx, data, repo, run_url=""):
    """Creates, updates or comments on the one tracking issue; returns what it did."""
    issues = []
    for page in range(1, 51):
        batch = _api(ctx, "GET", f"/repos/{repo}/issues?state=open&per_page=100&page={page}")
        if not isinstance(batch, list):
            raise RuntimeError("the issues list isn't a list")
        issues += batch
        if len(batch) < 100:
            break
    else:  # ours could be on a later page, and a second one must never be filed
        raise RuntimeError("more than 5000 open issues: can't tell whether the tracking issue exists")
    ours = [i for i in issues if "pull_request" not in i and MARKER in (i.get("body") or "")  # the repository is public: not a stranger's
            and ((i.get("user") or {}).get("login") == "github-actions[bot]" or i.get("author_association") == "OWNER")]
    issue = min(ours, key=lambda i: i["number"]) if ours else None
    m = issue and re.search(r"<!-- pinned-downloads-set: ([^>]*?) -->", issue.get("body") or "")
    old = {urllib.parse.unquote(x) for x in m[1].split()} if m else set()
    by_id = {r["id"]: r for r in data["results"]}
    broken = [r for r in data["results"] if r["result"] == "BROKEN"]
    carried = [by_id[i] for i in sorted(old) if i in by_id and by_id[i]["result"] == "UNCHECKED"]
    now = {r["id"] for r in broken + carried}
    if issue is None and not now:
        return "nothing broken and no issue open: nothing to do"
    run = f" ([run]({run_url}))" if run_url else ""
    body = [MARKER, "<!-- pinned-downloads-set: " + " ".join(urllib.parse.quote(i, safe="") for i in sorted(now)) + " -->", "",
            f"The weekly check of the downloads Locus pins in its code (`tools/pinned_downloads.py`, docs/design/ci.md) on {data['checked']}{run}: "
            + _summary(data), ""]
    if now:
        body += ["| Result | Pin | Address | Proof |", "|---|---|---|---|"] + _md_rows(broken) + _md_rows(carried, "was broken, couldn't be checked")
        body += ["", "Fix each pin where the code names it (or remove it); the next run updates this issue. Closing it is left to a person."]
    else:
        body += ["Nothing is broken any more. Close this issue once you've looked."]
    text = "\n".join(body)[:60000]
    if issue is None:
        return f"created issue #{_api(ctx, 'POST', f'/repos/{repo}/issues', {'title': 'Pinned downloads are broken', 'body': text})['number']}"
    _api(ctx, "PATCH", f"/repos/{repo}/issues/{issue['number']}", {"body": text})
    if now == old:
        return f"updated issue #{issue['number']}; the broken pins are the same"
    note = ("The broken pins changed: now " + ", ".join(md_code(i) for i in sorted(now))
            + ("; no longer broken: " + ", ".join(md_code(i) for i in sorted(old - now)) if old - now else "")) if now \
        else "Every pin that was broken checks out again: nothing is broken now"
    _api(ctx, "POST", f"/repos/{repo}/issues/{issue['number']}/comments", {"body": note + "." + run})
    return f"updated issue #{issue['number']} and commented"


def main(argv=None, ctx=None, root=ROOT, env=os.environ):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--list", action="store_true", help="read the pins and print them; no network")
    parser.add_argument("--markdown", metavar="FILE", help="append a Markdown report (for $GITHUB_STEP_SUMMARY)")
    parser.add_argument("--json", metavar="FILE", help="write the results as JSON")
    parser.add_argument("--issue", metavar="JSON", help="sync the tracking issue in $GITHUB_REPOSITORY from a --json file")
    args = parser.parse_args(argv)
    try:
        ctx = ctx or Ctx(env=env)
        if args.issue:
            with open(args.issue, encoding="utf-8") as f:
                data = json.load(f)
            run = f"{env.get('GITHUB_SERVER_URL', 'https://github.com')}/{env['GITHUB_REPOSITORY']}/actions/runs/{env['GITHUB_RUN_ID']}" if env.get("GITHUB_RUN_ID") else ""
            print(sync_issue(ctx, data, env["GITHUB_REPOSITORY"], run))
            return 0
        pins, errors = read_pins(root)
        for e in errors:
            print(f"error: {e}", file=sys.stderr)
        if errors and args.markdown:
            with open(args.markdown, "a", encoding="utf-8") as f:
                f.write("## Pinned downloads\n\nThe pins couldn't be read:\n\n" + "".join(f"- {md_code(e)}\n" for e in errors))
        if errors:
            return 2
        if args.list:
            print("\n".join(f"{p.id:<30} {p.algo}  {p.file}:{p.line}  {p.url}" for p in pins) + f"\n\n{len(pins)} pins.")
            return 0
        results = check_all(ctx, pins)
        data = to_data(ctx, results, find_notices(ctx, results))
        print(text_report(data))
        if args.json:
            with open(args.json, "w", encoding="utf-8") as f:
                json.dump(data, f, indent=1)
        if args.markdown:
            with open(args.markdown, "a", encoding="utf-8") as f:
                f.write(markdown_report(data))
        return 1 if data["summary"]["BROKEN"] else 0
    except Exception as e:  # noqa: BLE001 - exit 2, with the reason
        print(f"error: {type(e).__name__}: {e}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
