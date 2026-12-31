# Releasing Locus

The version lives in source, in `app/build.gradle.kts`:

```kotlin
versionCode = 15
versionName = "0.7.0"
```

Every build reads it from there: local builds, the GitHub release workflow and F-Droid's build server, which builds from the tagged commit and takes the version from source ([Build Metadata Reference](https://f-droid.org/docs/Build_Metadata_Reference/#UpdateCheckMode), `UpdateCheckMode: Tags`). Nothing overrides it from the environment.

| Release | Tag | versionCode | versionName |
|---|---|---|---|
| 0.1.0 | `v0.1.0` | 1 | 0.1.0 |
| 0.1.1 | `v0.1.1` | 2 | 0.1.1 |
| 0.1.2 | `v0.1.2` | 3 | 0.1.2 |
| 0.1.3 | `v0.1.3` | 4 | 0.1.3 |
| 0.1.4 | `v0.1.4` | 5 (APKs 53, 54) | 0.1.4 |
| 0.1.5 | `v0.1.5` | 6 (APKs 63, 64) | 0.1.5 |
| 0.1.6 | `v0.1.6` | 7 (APKs 73, 74) | 0.1.6 |
| 0.1.7 | `v0.1.7` | 8 (APKs 83, 84) | 0.1.7 |
| 0.2.0 | `v0.2.0` | 9 (APKs 93, 94) | 0.2.0 |
| 0.3.0 | `v0.3.0` | 10 (APKs 103, 104; Play bundle 100) | 0.3.0 |
| 0.4.0 | `v0.4.0` | 11 (APKs 113, 114; Play bundle 110) | 0.4.0 |
| 0.5.0 | `v0.5.0` | 12 (APKs 123, 124; Play bundle 120) | 0.5.0 |
| 0.6.0 | `v0.6.0` | 13 (APKs 133, 134; Play bundle 130) | 0.6.0 |
| 0.6.1 | `v0.6.1` | 14 (APKs 143, 144; Play bundle 140) | 0.6.1 |
| 0.7.0 | `v0.7.0` | 15 (APKs 153, 154; Play bundle 150) | 0.7.0 |

(0.1.0 and 0.1.1 were stamped by CI from the tag; their tagged source still says `1` / `"0.1.0"`. 0.1.2 is the first release whose tag carries its own version, so it's the first one F-Droid can build.)

## Version codes and APKs

Up to 0.1.3 a release was one universal APK whose versionCode was the number above. From 0.1.4, each release is **one APK per ABI** ([Configure multiple APKs](https://developer.android.com/build/configure-apk-splits), `splits { abi { … } }` in `app/build.gradle.kts`):

| Asset | ABI | versionCode | For |
|---|---|---|---|
| `locus-v<versionName>-arm64-v8a.apk` | arm64-v8a | `versionCode * 10 + 3` | almost every phone and tablet, ARM Chromebooks |
| `locus-v<versionName>-x86_64.apk` | x86_64 | `versionCode * 10 + 4` | only emulators and Intel or AMD Chromebooks |

So `versionCode = 5` gives 53 and 54. The number in `app/build.gradle.kts` stays the base code and still goes up by one per release; the APKs' codes are derived from it (`abiDigits` and `androidComponents.onVariants`). Why this scheme:

- The version decides first: every APK of a newer release has a higher code than every APK of an older one, so updates always work, and 53 is higher than v0.1.3's universal 4, so those installs update to the per-ABI APK.
- F-Droid builds one APK per ABI and expresses exactly this with `VercodeOperation: [10 * %c + 3, 10 * %c + 4]` ([Build Metadata Reference](https://f-droid.org/docs/Build_Metadata_Reference/#VercodeOperation): "Especially useful with apps that we want to compile for different ABIs"). See [FDROID.md](FDROID.md).
- Within a release x86_64 is higher, so a store prefers the native APK on an x86_64 device that can also run ARM through translation. Digits 1 and 2 are reserved for armeabi-v7a and x86.

**Only 64-bit.** The Linux runtime (proot, `core/linux/src/main/jniLibs`) and LiteRT-LM (`litertlm-android`) ship arm64-v8a and x86_64 libraries only, so Locus can't run on a 32-bit-only device. The armeabi-v7a and x86 libraries that SQLite (`libsqliteJni.so`, ~1.2 MB each), DataStore and Compose graphics bring were dead weight in the universal APK; no APK includes them now.

**No universal APK.** It would hold both LiteRT-LM libraries (22.7 MB + 26.8 MB uncompressed), the bulk of today's 30 MB universal APK, right at IzzyOnDroid's per-APK limit; it would also be a third APK for F-Droid to verify, with a versionCode that would have to sort below the per-ABI ones. x86_64 phones are effectively gone, so the arm64-v8a APK is the one to link to, and the release notes say so.

Sizes measured from `./gradlew :app:assembleRelease` on 2026-11-01 (0.1.3 source): arm64-v8a 17,053,000 bytes, x86_64 18,037,083 bytes, against 29,999,537 bytes for the universal APK from the same source.

`./gradlew :app:assembleRelease -Plocus.abi=arm64-v8a` builds just one ABI; F-Droid's recipe does that once per build entry. Debug builds are split the same way (`app-arm64-v8a-debug.apk`); `installDebug` picks the device's ABI.

## APK size

The release workflow's build job runs `tools/apk_size.py` on both APKs it has just built: it prints what takes the space, and stops the release when the arm64-v8a APK is above **40 MiB**. Signing adds a few KB. That line is Locus's own, to catch something big added by accident. No store Locus is in needs it: GitHub and Google Play allow far larger files.

Until 2026-12-23 the line was 28 MiB, because [IzzyOnDroid](FDROID.md#izzyondroid) takes "up to 30 megabytes per app". Locus isn't there, and its AI policy would likely turn Locus down, so features no longer wait for that. A smaller download is still better: when a change adds a lot, ask whether it's worth it.

Run it yourself on any APK: `python3 tools/apk_size.py [--max-mib 40] <apk>`. Native libraries are stored compressed (`useLegacyPackaging = true`, for proot), so the compressed column is the download.

v0.4.0's arm64-v8a APK, 28,334,232 bytes (27.0 MiB):

| What | In the APK | Installed |
|---|---|---|
| LiteRT-LM (`liblitertlm_jni.so`) | 9.9 MB | 22.7 MB |
| dex | 7.7 MB | 15.5 MB |
| llama.cpp, ggml and libc++ | 3.2 MB | 8.4 MB |
| ggml CPU variants (7) | 2.6 MB | 6.3 MB |
| resources (`resources.arsc` 2.3 MB) | 2.7 MB | 3.3 MB |
| other native (SQLite, proot, terminal, …) | 0.8 MB | 1.6 MB |
| assets (Mermaid 0.75 MB) | 1.1 MB | 3.6 MB |

From 2026-12-19 one duplicate ggml CPU variant is gone (0.37 MB; [llamacpp.md](design/llamacpp.md#cpu-variants)). `main` on that day, with it gone, built a 28,652,280-byte (27.32 MiB) unsigned arm64-v8a APK: dex and resources had grown 0.7 MB since v0.4.0. Release 0.6.0 is about 27.85 MiB. If the check fails, look at the table it prints against this one before raising the line.

## 16 KB pages

From **2027-02-01** Google Play refuses updates that don't support devices with 16 KB memory pages ([Android's page-size guide](https://developer.android.com/guide/practices/page-sizes), read 2026-12-25). `tools/check_page_size.py <apk or aab>` checks what can be read from the file, with no key and nothing to install:

- Every `LOAD` segment of every arm64-v8a and x86_64 library is aligned to at least 16 KB.
- `GNU_RELRO` ends on a 16 KB boundary, or no writable data follows it in its segment. Otherwise that data becomes read-only on a 16 KB device and the app crashes.
- In an APK, a library stored uncompressed starts on a 16 KB boundary. Locus's are compressed, so this only matters if that changes.
- A bundle's own setting is `PAGE_ALIGNMENT_16K`, the value `bundletool dump config --bundle=X.aab | grep alignment` shows.

It prints a line per library and fails when it finds no 64-bit library at all. The release workflow runs it on both APKs before they are signed. The pre-release checks run it on the arm64-v8a APK and on the Play bundle, which the release workflow doesn't build. **Before uploading a bundle to Play, run it on that exact file.**

If a library fails: one built here needs the linker flags in `tools/build-proot.sh`, `tools/build-llama.sh` or `core/terminal/src/main/jni/Android.mk`; one from a dependency needs a newer version of it.

It doesn't show that the app runs on such a device: code can still assume 4 KB pages. That needs a run on a 16 KB emulator image or a phone in 16 KB mode.

## Steps

1. **Bump the version** in `app/build.gradle.kts`:
   - `versionCode`: the previous code plus one. It must only ever go up; Android refuses to update to a lower code.
   - `versionName`: the new [semantic version](https://semver.org/), without a `v`. Pre-releases use a suffix, e.g. `0.2.0-beta.1`.
2. **Write the changelogs:**
   - `CHANGELOG.md`: first run `python3 tools/changelog.py`, which moves the entries in `changelog.d/` under `## [Unreleased]`; then rename `## [Unreleased]` to `## [<versionName>] - <YYYY-MM-DD>` and start a new empty `## [Unreleased]` above it.
   - `fastlane/metadata/android/en-US/changelogs/<code>.txt`: a plain-text summary for F-Droid's "What's new", at most 500 characters ([All About Descriptions](https://f-droid.org/docs/All_About_Descriptions_Graphics_and_Screenshots/)). The file name is the APK's versionCode, with no padding, and each ABI has its own: for `versionCode = 5`, write `53.txt` and `54.txt` with the same text.
3. **Update docs/ROADMAP.md: what shipped, what is in progress, what is next.**
4. **Commit** (`Release 0.1.2`) and merge to `main`.
5. **Run the pre-release checks** on that commit: `tools/prerelease.sh --serial <phone> --previous v<last version>` ([design/prerelease.md](design/prerelease.md)). Tag only when the report says READY. A failed or missing check stops the release, unless its reason is written in the release issue (and given with `--reason`).
6. **Tag that commit** `v<versionName>` and push the tag:
   ```sh
   git tag -a v0.1.2 -m "Locus 0.1.2"
   git push origin v0.1.2
   ```
   Or run the Release workflow by hand on `main` with a new tag as input; it tags the commit it runs on. The workflow refuses any commit that isn't on `main`, and a tag that already exists on another commit ([What the workflow enforces](#what-the-workflow-enforces)). To retry a failed run for an existing tag, run the workflow from the tag (Use workflow from → the tag), not from `main`; that runs the tag's own copy of `release.yml`. If the fix is a new commit (including a fix to `release.yml`), bump the version and release a new tag.
7. **The Release workflow** (`.github/workflows/release.yml`, see [How the workflow signs](#how-the-workflow-signs)):
   - fails before building if the signing key is missing, the commit isn't on `main`, or the tag already exists on another commit ([What the workflow enforces](#what-the-workflow-enforces));
   - fails unless the tag is exactly `v` + `versionName` and both per-ABI changelogs exist;
   - runs the tests and builds unsigned release APKs in one job, one ABI at a time (`:app:clean :app:assembleRelease -Plocus.abi=<abi> -Plocus.unsigned=true`, exactly as F-Droid's recipe builds them, so they reproduce). A second job signs them with Locus's key, attests their build provenance and publishes `locus-<tag>-arm64-v8a.apk` and `locus-<tag>-x86_64.apk` as a GitHub release, with `SHA256SUMS.txt` and the R8 mapping (one mapping: the code is the same in both APKs, and the job checks the two are identical).
   - publishes no debug APK. A debuggable APK lets anyone with adb read the app's data, so debug builds are never signed with the release key and are a separate app (`dev.locus.debug`, "Locus Debug") that can't install over Locus. Use the R8 mapping to read release stack traces.
   If the check fails, fix the version or delete the tag (`git push origin :refs/tags/v0.1.2`), then tag again.
8. **F-Droid** (once Locus is in F-Droid): nothing to do. With `AutoUpdateMode: Version` and `UpdateCheckMode: Tags`, F-Droid's `checkupdates` finds the new tag, reads the version from source and adds a build ([fdroiddata CONTRIBUTING.md](https://gitlab.com/fdroid/fdroiddata/-/blob/master/CONTRIBUTING.md): "F-Droid will build new versions from tags automatically"). If reproducible builds are set up (`Binaries:` in the F-Droid metadata, see [FDROID.md](FDROID.md)), F-Droid downloads `locus-v<versionName>-<abi>.apk` from the GitHub release and publishes it only if its own build matches byte for byte. So:
   - don't rename the release assets;
   - don't re-upload or rebuild an APK after the tag;
   - build the published APK from a clean checkout of the tag (the workflow does).
9. **Move the update test on:** set `FROM_TAG` in `tools/release_apks.sh` to the new tag ([TESTING.md](TESTING.md#update-test)).

## What the workflow enforces

A real (not dry) run starts with a small **Release checks** job, before anything is built. It runs `tools/release_guard.py` (tests: `python3 -m unittest discover -s tools -p 'test_*.py'`) and stops the run when:

- **the signing key is missing.** In `springmusk026/locus`, an empty `LOCUS_KEYSTORE_B64` is an error: the release would be signed with a throwaway key, and no existing install could update to it (Android and the in-app updater both reject a key change). The sign job checks again before signing. A fork has no key, so there it's only a warning and the fork's release is signed with a throwaway key, as before.
- **the commit isn't on `main`.** The job fetches the history of every branch (commits only, no file contents) and runs `git merge-base --is-ancestor <commit> origin/main`. A tag on a commit that never reached `main`, or a run by hand from another branch, publishes nothing. Merge first, then tag.
- **the tag already exists on another commit.** `gh release create --target` is ignored when the tag exists, so a run by hand on `main` for an older tag (the natural retry after a failed tag push) would publish `main`'s newer build under the old tag, and F-Droid, which builds from the tag, would compare the wrong source. An existing tag must resolve to the commit the run builds; retry from the tag itself, or bump the version.

The build job uses no Gradle cache at all (`cache-disabled`; Gradle User Home also holds transform outputs such as dexed dependency jars) and runs Gradle with `--no-build-cache`, so no output from another workflow reaches a release APK, matching the setup F-Droid's reproducibility was checked with ([FDROID.md](FDROID.md)). Dependencies still come from the cache, each checked against `gradle/verification-metadata.xml`; Robolectric's test jars come from CI's cache, so a Maven Central hiccup during the tests doesn't fail the release.

And for every run:

- **One release per version at a time.** The concurrency group is the version (`release-v0.2.0`), from the pushed tag or the `tag` input, so a tag push and a run by hand for the same version can't both publish: the second waits, then `gh release create` fails because the release exists. A dry run keeps a group per branch (`release-dry-run-<ref>`).

A dry run checks neither the key nor the branch: it reads no secrets and can run on any branch, also in a fork.

These checks catch mistakes; they don't stop someone with write access. A run by hand uses `release.yml` from the branch it runs on, so a branch can change the checks themselves. What stops that is the `release` environment's rules below, once the owner has set them: with the key only in the environment and a `v*`/`main` policy, no job on another ref can get the key.

## How the workflow signs

`release.yml` has two jobs, so the signing key and the build never share a machine:

| Job | Does | Can reach |
|---|---|---|
| **Unsigned build** | Checks the tag, runs the tests, then builds each ABI from a clean app module with `./gradlew :app:clean :app:assembleRelease -Plocus.abi=<abi> -Plocus.unsigned=true` and checks the two R8 mappings are identical. Uploads `locus-<tag>-<abi>.apk` (unsigned) and the mapping as the `release-unsigned` workflow artifact. | The repository, read-only. No secrets. |
| **Sign and publish** | Downloads that artifact and signs each APK with `apksigner`. Checks the signed APK is the unsigned one plus a signing block, writes `SHA256SUMS.txt`, attests build provenance and runs `gh release create`. Checks out no code and runs no Gradle. | The keystore secrets (in the `release` environment), `contents: write`, and an OIDC token for the attestation. |

So nothing the build runs (Gradle, its plugins, every dependency, the tests) can read the key or write to the repository. The signing job runs only `apksigner`, `sha256sum` and `gh`.

**Signing details.** `-Plocus.unsigned=true` builds the release APKs without any signing config (`app-<abi>-release-unsigned.apk`). The signing job uses `apksigner` from build-tools 36.1.0 with the same scheme AGP used up to 0.1.5: v2 only, no v1, v3 or v4 (`apksigner verify --print-certs` on the 0.1.5 APK shows v2 alone). `--alignment-preserved true` stops apksigner 35+ from redoing the zip padding. A step in the job then checks that every byte before the signing block, and the central directory, match the unsigned build. That is what F-Droid's signature copying needs ([FDROID.md](FDROID.md#reproducible-builds)). Checked locally on 0.1.5 source: without `--alignment-preserved` the zip entries change; with it, only the signing block is added.

**Local builds** are unchanged. `./gradlew :app:assembleRelease` signs with your debug key. Set `LOCUS_KEYSTORE_FILE`, `LOCUS_KEYSTORE_PASSWORD` and `LOCUS_KEY_ALIAS` to sign with a real key. `-Plocus.unsigned=true` gives unsigned APKs, as CI and F-Droid build them.

### Signing key

The workflow reads `LOCUS_KEYSTORE_B64` (the keystore, base64), `LOCUS_KEYSTORE_PASSWORD` and `LOCUS_KEY_ALIAS` as secrets, in the sign job only; the Release checks job sees only whether `LOCUS_KEYSTORE_B64` is set (`secrets.LOCUS_KEYSTORE_B64 != ''`), never the key. Both jobs run in the `release` environment, so `secrets.*` finds the three either as repository secrets or as `release` environment secrets (an environment secret wins over a repository secret of the same name); moving them needs no change to the workflow. The names must stay exactly these: under any other name, Release checks stops the run. Without `LOCUS_KEYSTORE_B64` in a fork, the workflow signs with a throwaway key and says so in the release notes.

The Release checks and sign jobs run in a `release` [environment](https://docs.github.com/en/actions/deployment/targeting-different-environments/using-environments-for-deployment), which GitHub creates on first use. **It exists now**: the 0.1.6 release created it on 2026-11-05. As of that day it has no protection: no protection rules, no deployment branch or tag policy, no secrets of its own (the three keystore secrets are still repository secrets, which is why 0.1.6 signed with the real key), and admins can bypass it. That works, but anything that can start the sign job can use the key. The workflow can't change repository settings; these are for the owner to do by hand, in Settings → Environments → `release` (and Settings → Secrets and variables → Actions):

- [ ] Move the three secrets from repository secrets into the environment's secrets, under the same names, then delete the repository copies. Repository secrets are readable by any workflow on any branch that someone with write access pushes; environment secrets only by jobs that the environment's rules let in. Add the environment copies first: a real release between the two steps would otherwise stop at Release checks (nothing is published; rerun it).
- [ ] Deployment branches and tags: "Selected branches and tags", with the tag rule `v*` and the branch `main` (a release run by hand runs on `main`).
- [ ] Required reviewers (the owner), so each release waits for a click before the key is used. Release checks and the sign job each ask: once before the build and once before signing.
- [ ] Optionally, untick "Allow administrators to bypass configured protection rules", so the rules above apply to the owner's account too.

Check the state with `gh api repos/springmusk026/locus/environments/release` (`protection_rules`, `deployment_branch_policy`) and `gh secret list --env release`. A dry run doesn't use the environment, so only the next real release tests a change: a branch or tag policy that leaves out the ref the workflow runs on stops Release checks before anything is built, and the release can be rerun after fixing the rule.

A dry run uses no environment and reads no secrets.

### Dry run

Actions → Release → Run workflow, pick a branch, tick **Dry run**. The workflow builds `v<versionName>` from that branch, signs it with a key it generates on the spot, and uploads the signed APKs, the mapping and `SHA256SUMS.txt` as the `release-dry-run` artifact. It creates no tag, no release and no attestation, and needs no environment, no key and no particular branch (Release checks only notes that it's a dry run). Use it to check changes to `release.yml`. From the command line:

```sh
gh workflow run release.yml --ref <branch> -f dry-run=true
```

### Verifying a release

Each release's APKs and mapping carry a [build provenance attestation](https://docs.github.com/en/actions/security-for-github-actions/using-artifact-attestations/using-artifact-attestations-to-establish-provenance-for-builds) (`actions/attest-build-provenance`). It's signed through Sigstore and says which workflow, commit and run built the file. To check a downloaded APK (GitHub CLI 2.49 or newer):

```sh
gh attestation verify locus-v0.1.6-arm64-v8a.apk \
  --repo springmusk026/locus \
  --signer-workflow springmusk026/locus/.github/workflows/release.yml
```

It prints the commit and the workflow run; the commit should be the one the tag points to. Also check the signing key, which is what Android checks on every update:

```sh
apksigner verify --print-certs locus-v0.1.6-arm64-v8a.apk   # SHA-256 digest 0fc4ab07…490e1b
sha256sum -c --ignore-missing SHA256SUMS.txt
```

Releases up to 0.1.5 have no attestation.

## Developer verification

Google's [Android developer verification](https://developer.android.com/developer-verification) starts its global rollout in January 2027 and then extends to every install source. The release key has to be registered for `dev.locus` in Play Console, separately from the key Play signs with, or GitHub installs and updates will need Android's advanced flow. The steps, the fingerprint and the sources are in [DISTRIBUTION.md](DISTRIBUTION.md#owner-checklist-register-the-github-release-key).

Google's help page asks for proof when adding a key. The release that carries `app/src/main/assets/adi-registration.properties` is a normal one: commit the file, tag as usual, then upload that release's arm64 APK to the console.

## Rules of thumb

- Never move or reuse a tag once it's pushed: F-Droid may already have built it.
- One tag per versionCode. If a release is broken, ship the next patch version.
- The prebuilt proot libraries in `core/linux/src/main/jniLibs` must be what `tools/build-proot.sh` produces from its pinned sources; F-Droid rebuilds them and the APKs only match if they're identical. If you change the script or its pins, commit the **Native libs** workflow's `jniLibs` artifact (it runs on the pull request and fails while the committed files differ from a clean Linux build). Don't commit a macOS build: the script needs GNU awk, and proot built with macOS's awk is broken on arm64 ([FDROID.md](FDROID.md#binaries-in-the-source-tree)).
- Before submitting a release to F-Droid, check it reproduces: [FDROID.md](FDROID.md#reproducible-builds).
