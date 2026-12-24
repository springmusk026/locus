#!/usr/bin/env python3
"""Runs Gradle in CI, waiting when a server refuses a download, and trims what Gradle caches (#909).

  python3 tools/ci_gradle.py run lintDebug detekt --continue   ./gradlew with these arguments
  python3 tools/ci_gradle.py cache-start                       before Gradle: from here on, note what is used
  python3 tools/ci_gradle.py cache-trim                        after Gradle: drop build outputs not used since

Why, with the measurements: docs/design/ci.md, "Refused downloads" and "Gradle caching".
"""

import datetime
import email.utils
import glob
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import zipfile

# Seconds before each new try when the server names no time itself. Few and far apart: Maven Central's advice for
# a 429 is "not to retry harder" (https://central.sonatype.org/faq/429-error/, read 2026-12-24).
WAITS = (60, 120, 240)
# Waiting longer in one job makes less sense than running the job again later, on another machine.
MAX_TOTAL_WAIT = 600

FAILURE = re.compile(r"^\* What went wrong:\n(.*?)(?=^\* (?:Try|Exception is|What went wrong):|\Z)", re.M | re.S)
REFUSED = re.compile(r"Received status code (?:408|429|5\d\d) from server")
URL = re.compile(r"Could not (?:GET|HEAD) '(https://[^'\s]+)'")
BROKEN = re.compile(r"timed out|Connection re(?:set|fused)|terminated the handshake|Premature end of")
# Gradle leaves out why a plugin's marker couldn't be fetched, so a refusal reads like a plugin that doesn't exist.
PLUGIN = re.compile(r"could not resolve plugin artifact '([\w.-]+):([\w.-]+):([\w.+-]+)'")
ASKABLE = ("repo.maven.apache.org", "plugins.gradle.org", "dl.google.com")


def refused_urls(output):
    """The addresses to ask again if refused downloads are all that failed, else None.

    Every failure must be a download: with a failing test among them, a new run could turn a real failure green.
    """
    failures = FAILURE.findall(output)
    urls = []
    for failure in failures:
        found = [u for u in URL.findall(failure) if u.split("/")[2] in ASKABLE]
        plugin = PLUGIN.search(failure)
        if plugin:
            group, name, version = plugin.groups()
            path = f"{group.replace('.', '/')}/{name}/{version}/{name}-{version}.pom"
            urls += [f"https://repo.maven.apache.org/maven2/{path}", f"https://plugins.gradle.org/m2/{path}"]
        elif REFUSED.search(failure) or (URL.search(failure) and BROKEN.search(failure)):
            urls += found
        else:
            return None
    return list(dict.fromkeys(urls)) if failures else None


def retry_after(value, now=None):
    """Seconds from a Retry-After header (a number or a date), or None."""
    if not value:
        return None
    if value.strip().isdigit():
        return int(value)
    try:
        when = email.utils.parsedate_to_datetime(value)
    except (TypeError, ValueError):
        return None
    if when.tzinfo is None:
        when = when.replace(tzinfo=datetime.timezone.utc)
    return max(0, round(when.timestamp() - (time.time() if now is None else now)))


def ask(url):
    """(status, Retry-After in seconds or None); status 0 when there is no answer."""
    try:
        with urllib.request.urlopen(urllib.request.Request(url, method="HEAD"), timeout=20) as answer:
            return answer.status, None
    except urllib.error.HTTPError as error:
        return error.code, retry_after(error.headers.get("Retry-After"))
    except (OSError, ValueError):
        return 0, None


def run_once(command):
    """Runs the command, passing its output through; (exit code, output)."""
    lines = []
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as process:
        for raw in process.stdout:
            sys.stdout.buffer.write(raw)
            sys.stdout.buffer.flush()
            lines.append(raw.decode("utf-8", "replace"))
    return process.returncode, "".join(lines)


def run(command, sleep=time.sleep, ask=ask):
    waited = 0
    for wait in (*WAITS, None):
        code, output = run_once(command)
        if code == 0:
            return 0
        urls = refused_urls(output)
        if urls is None:
            return code
        answers = [(url, *ask(url)) for url in urls[:4]]
        for url, status, after in answers:
            print(f"{url}: {status or 'no answer'}{'' if after is None else f', Retry-After {after} s'}")
        if answers and all(status == 404 for _, status, _ in answers):
            print("::error::The server says this file doesn't exist: not a refused download.")
            return code
        if wait is None:
            break
        wait = max([wait, *(after for *_, after in answers if after is not None)])
        if waited + wait > MAX_TOTAL_WAIT:
            print(f"The server asks for {wait} s.")
            break
        print(f"::warning::A download was refused. Nothing else failed, so Gradle runs again in {wait} s.", flush=True)
        sleep(wait)
        waited += wait
    print(f"::error::Downloads were still refused after waiting {waited} s. This isn't the code: run the job again later.")
    return code


def user_home():
    return os.environ.get("GRADLE_USER_HOME") or os.path.join(os.path.expanduser("~"), ".gradle")


def start_file(home):
    return os.path.join(home, ".locus-cache-start")


def cache_start(home, now=None):
    """Forgets when cached files were last used, so that cache-trim can tell what this job used.

    The same steps as the open-source clean-up of gradle/actions v4 (cache-cleaner.ts): Gradle notes each use in
    journal-1, and takes a file it has no note for as last used when it was written.
    """
    journal = os.path.join(home, "caches", "journal-1")
    os.makedirs(journal, exist_ok=True)
    for name in os.listdir(journal):
        os.remove(os.path.join(journal, name))
    with open(os.path.join(journal, "file-access.properties"), "w") as file:
        file.write("inceptionTimestamp=0\n")
    with open(start_file(home), "w") as file:
        file.write(str(int((time.time() if now is None else now) * 1000)))


# Downloads stay (nothing is older than 0): dropping the ones a run didn't open is what made the next run fetch
# them again. The rest can be made again from what is there.
INIT = """beforeSettings {{ settings ->
    settings.caches {{
        cleanup = Cleanup.ALWAYS
        downloadedResources.setRemoveUnusedEntriesOlderThan(0L)
        releasedWrappers.setRemoveUnusedEntriesOlderThan(0L)
        createdResources.setRemoveUnusedEntriesOlderThan({start}L)
        buildCache.setRemoveUnusedEntriesOlderThan({start}L)
    }}
}}
"""


def size_mb(path):
    total = 0
    for folder, _, files in os.walk(path):
        for name in files:
            total += os.lstat(os.path.join(folder, name)).st_size
    return total // 1_000_000


def sizes(home):
    caches = os.path.join(home, "caches")
    return ", ".join(f"{name} {size_mb(os.path.join(caches, name))} MB" for name in sorted(os.listdir(caches)))


def cache_trim(home, gradlew):
    """Two empty builds with Gradle's own clean-up on. A trim that fails only leaves the cache bigger."""
    try:
        with open(start_file(home)) as file:
            start = int(file.read())
        os.remove(start_file(home))
        # The daemon writes down what it used when it ends.
        subprocess.run([gradlew, "--stop"], check=True, stdout=subprocess.DEVNULL)
        print(f"Before: {sizes(home)}")
        with tempfile.TemporaryDirectory() as project:
            # Gradle only cleans a cache the build opened. A jar on the build script's classpath opens the one with
            # the transforms, the biggest of those that grow with every merge.
            files = {
                "settings.gradle": 'rootProject.name = "trim"\n',
                "build.gradle": 'buildscript { dependencies { classpath files("empty.jar") } }\n',
                "init.gradle": INIT.format(start=start),
            }
            for name, text in files.items():
                with open(os.path.join(project, name), "w") as file:
                    file.write(text)
            zipfile.ZipFile(os.path.join(project, "empty.jar"), "w").close()
            command = [gradlew, "-p", project, "-I", os.path.join(project, "init.gradle"), "--no-daemon", "--offline", "--build-cache"]
            command += ["-DGRADLE_ACTIONS_SKIP_BUILD_RESULT_CAPTURE=true", "-q", "help"]
            subprocess.run(command, check=True, stdout=subprocess.DEVNULL)
            # Gradle only marks an unused transform the first time, for builds running next to it, and deletes it
            # when a later clean-up finds the mark over 6 hours old. No other build runs here.
            for mark in glob.glob(os.path.join(home, "caches", "*", "transforms", ".internal", "gc", "*", "soft.deleted")):
                os.utime(mark, (0, 0))
            subprocess.run(command, check=True, stdout=subprocess.DEVNULL)
        print(f"After: {sizes(home)}")
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        print(f"::warning::The Gradle cache wasn't trimmed: {error}")
    return 0


def main(args):
    if args[:1] == ["run"] and len(args) > 1:
        return run(["./gradlew", *args[1:]])
    if args == ["cache-start"]:
        cache_start(user_home())
        return 0
    if args == ["cache-trim"]:
        return cache_trim(user_home(), os.path.abspath("gradlew"))
    print(__doc__)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
