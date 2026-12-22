# Memory budget: Play's memory vital (#658)

From **2027-02-15**, Google Play treats memory use as a core vital. An app above the threshold for its
RAM tier and process state "may see reduced app visibility and publishing capabilities". This page
covers what Play measures, what Locus uses today, what Locus now does about it, and what the owner
should watch in Play Console.

Sources were read on 2026-12-22. Numbers were cross-checked between the Android vitals page and the
Play Console help page, and they match.

- Android vitals overview and thresholds: https://developer.android.com/topic/performance/vitals
- The metric: https://developer.android.com/google/play/vitals/memory-usage
- How to fix it: https://developer.android.com/topic/performance/issues/memory-usage
- Play product requirements ("Memory usage optimization"): https://support.google.com/googleplay/android-developer/answer/18852573
- Android Developers Blog, 2026-08-26: https://developer.android.com/blog/posts/elevating-app-quality-reducing-memory-usage-and-improving-device-migration
- Android's own limits, which count differently (see below): Memory Limiter (Android 17),
  https://source.android.com/docs/core/perf/memory-limiter; background role limits (Android 18 beta),
  https://developer.android.com/about/versions/18/behavior-changes-all; what they count,
  https://developer.android.com/topic/performance/memory/app-memory-budgets

## What Play measures

**Metric: memory usage (anonymous RSS + swap).** This is the app's pages that no file backs, both
resident and swapped to zRAM: the Java/Kotlin heap, native `malloc`, thread stacks, anonymous `mmap`,
and software `Bitmap` pixels (which live on the native heap). In Google's words, it "excludes files
stored on the device, such as code or assets". The OS can drop clean file-backed pages under pressure.
It can't drop anonymous pages; it can only compress them, and compressed pages still count.

What Play's metric leaves out (Android's own limits don't, see below):
- clean file-backed mappings: code, `.so` files, and a model file read through `mmap` that stays
  file-backed;
- `Bitmap.Config.HARDWARE` pixels, which are in graphics memory.

**Evaluation.** Play takes each day's 90th percentile (P90) and evaluates it over a rolling 7 days. Each
process state and RAM tier pair is checked on its own. The metric covers Android 13 (API 33) and later.
The Play help page says data is "reported on Android 16+". The vitals pages say Android 13+. This
document assumes Android 13+, which is the stricter reading.

**Process state** comes from each process's `oom_score_adj`:

| Bucket | oom_score_adj | Locus |
|---|---|---|
| Foreground | 0–199 | an activity on screen |
| User-perceived services | 200–249 | `AgentService` (foreground service): agent runs, scheduled runs, and on-device replies with the screen off. Also the moment just after the user leaves the app (`pause-activity`, `stop-activity`) |
| Background | 250–699, 800–899 | WorkManager jobs without a foreground service |
| Cached | 700–799, 900–999 | no threshold; debug only |

Vitals breaks the metric down by process name, which includes WebView's isolated sandboxes. Play
evaluates them under our UID.

**Thresholds for apps** (P90, by `ActivityManager.MemoryInfo.totalMem`; binary units, 1 GB = 1024 MB;
each range includes its lower bound and excludes its upper bound):

| Tier (totalMem) | Foreground | User-perceived services | Background |
|---|---|---|---|
| under 3200 MB | none | none | none |
| 4 GB (3200–4800 MB) | 2.00 GB | 1.00 GB | 1.00 GB |
| 6 GB (4800–6800 MB) | 2.25 GB | 1.25 GB | 1.25 GB |
| 8 GB (6800–9216 MB) | 2.25 GB | 1.50 GB | 1.50 GB |
| 12 GB (9216–14336 MB) | 3.25 GB | 1.75 GB | 1.75 GB |
| 16 GB (14336–18432 MB) | 4.25 GB | 2.00 GB | 2.00 GB |
| 18432 MB and up | none | none | none |

**Bitmap memory** has its own thresholds: 200 MB for user-perceived services and background, 400 MB
cached, and no limit in the foreground. It is measured on Android 16+. Play says bitmaps "should not be
held in memory for extended periods of time in non-visible app states". The thresholds are "slightly
above zero" so an app has time to react to `onTrimMemory`.

**Category.** Games get higher limits, but the category comes from Store settings, and picking a
category for the limits breaks Play's Metadata policy. Locus is an app.

**On-device ML.** No source mentions an exemption or special treatment for ML or LLM apps. Android's
Memory Limiter exempts only "the default on-device sandboxed inference service" (the system's AICore).
That exemption covers neither Play's vital nor apps that bundle their own runtime.

## Android's own limits count mapped files too

Play's metric only ranks the app. Android itself limits memory at run time, and it counts something else:

| | Counts | Mapped GGUF weights |
|---|---|---|
| Play vitals | anonymous RSS + swap | not counted |
| Android 17 Memory Limiter: per app, 4 GiB on a 12 GB phone and 3 GiB on an 8 GB phone when not visible; past it the kernel reclaims, and can end the process | the app's cgroup (`memory.current`), including resident file pages charged to it | counted while resident |
| Android 18 background role limits: per process with no visible UI, `specialUse` and `dataSync` services included, every app whatever its target SDK. A soft limit that reclaims and slows | resident anonymous memory + resident file cache, not swap | counted while resident |

Android 18 is in beta: the numbers aren't final and the limits are being switched on in stages. #772 tracks
testing them. Google also warns against using the vitals numbers as a target for the platform's limits.

So mapped weights are cheap only for Play's metric. For that reason the 65% rule counts the whole file
whatever its quantisation, and only the Play budget uses the repacked share.

## What this means for Locus's engines

### llama.cpp (GGUF): the weights are mostly anonymous

Locus loads GGUF files with `LLAMA_LOAD_MODE_MMAP` (`locus_llama.cpp`), and the old docs took that to
mean the weights were file-backed. **For most downloads that is wrong on phones.** Checked in the source
at the pinned tag b12066:

- `llama_model_default_params()` sets `use_extra_bufts = true` (`src/llama-model.cpp`), and Locus
  doesn't change it. `make_cpu_buft_list` then offers `CPU_REPACK` before the plain CPU buffer.
- `ggml_repack_get_optimal_repack_type` (`ggml/src/ggml-cpu/repack.cpp`) decides per tensor. On arm64
  with NEON and dotprod or i8mm:

| Tensor type | On an arm64 phone |
|---|---|
| Q4_0, Q4_K, Q5_K, Q6_K, Q8_0, IQ4_NL, MXFP4, Q1_0 | copied into `CPU_REPACK`: anonymous |
| Q2_K | stays mapped (its repack is for AVX-512 and RISC-V only) |
| Q3_K, Q4_1, Q5_0, Q5_1, IQ1/IQ2/IQ3, IQ4_XS, TQ, F16, BF16, F32 | stays mapped (no repack) |

- Only the default CPU buffer can wrap the mapping (`is_default_buft`). `CPU_REPACK` is allocated and
  filled from it, so those weights are ordinary anonymous memory. The mapped originals are clean file
  pages: they add to RSS but not to Play's figure.
- A tensor is repacked only if its row count divides by 4 or 8, which is true of nearly all of them. An
  embedding used only for lookups stays mapped. One that is also the output layer has an output copy that
  is repacked.

An independent report on arm64 shows the same thing: Gemma 2 2B Q4_0 logged `CPU_Mapped` 1552 MiB plus
`CPU_REPACK` 1513 MiB, 3.2 GB of RAM against 1.7 GB with repack off
([llama.cpp #19578](https://github.com/ggml-org/llama.cpp/issues/19578), closed as stale). Locus's own
figure on a phone isn't measured yet.

A quantised file is a mix: a Q4_K_M has Q4_K and Q6_K tensors, both repacked, and a Q3_K_M or Q2_K has
some Q4_K, Q5_K or Q6_K tensors among types that aren't. Locus counts 100% of the file for the repacked
types, 0% for the mapped ones, and 50% for Q2_K and Q3_K files (an estimate, not measured). So the
anonymous footprint is roughly:

    repacked share × file size + KV cache + compute buffers + the app itself

A 2.5 GB Q4_K_M 4B model is over the 1.75 GB background limit of a 12 GB phone before any KV cache.

### Proposal for the owner: keep the weights mapped when they don't fit (not done)

This needs the owner's yes, because it changes the native library and slows prompts.

**What changes.** `nativeLoad` gets a `repack` flag, and `locus_llama.cpp` sets
`mp.use_extra_bufts = repack`. Kotlin passes `false` only when the model is over this phone's background
limit with repack and under it without. No new dependency and no llama.cpp patch. It doesn't affect any
other buffer: Locus builds with KleidiAI off, and `CPU_REPACK` is the only extra buffer on arm64.

**What it saves.** The repacked share of the file, so about 2.5 GB for a 2.5 GB Q4_K_M. By our formula
(estimates, not measured), a 4B model with 112 KiB of KV cache per token goes from about 4.0 GB at 8K to
about 1.5 GB, under a 12 GB phone's 1.75 GB. **At 16K it still wouldn't fit**: the KV cache alone is
1.75 GB. The flag therefore has to be chosen together with the context, and models imported at 16K keep
their context today.

**What it doesn't fix.** It lowers Play's figure, **not Android 18's limit**. That limit counts resident file
pages, and a reply reads nearly all the weights for every token, so they are part of the active working
set. If the limit is below what the model needs, Android would keep dropping weights and reading them back
from storage, which could make screen-off replies much slower (an inference, not measured; #772). Keeping
repack doesn't avoid the limit either: the copy is resident anonymous memory and is counted. Mapping does
avoid holding both the file's pages and the copy (1.7 GB against 3.2 GB in #19578), but the file's pages are
clean and Android can drop them after the copy. For Android 18, what helps is a smaller model or context in
the background, and unloading soon after a run.

**What it costs.** Upstream's own measurements, repack on against off (tokens per second):

| Quant | Device | Prompt | Generation | Source |
|---|---|---|---|---|
| Q5_K_M, LFM2 1.2B | Exynos 2400 phone, 3 threads | 67.8 vs 29.6 (2.3×) | 22.6 vs 21.7 (1.04×) | [#18860](https://github.com/ggml-org/llama.cpp/pull/18860) |
| Q6_K, LFM2 1.2B | Exynos 2400 phone, 3 threads | 70.4 vs 28.8 (2.4×) | 21.8 vs 21.0 (1.04×) | [#18888](https://github.com/ggml-org/llama.cpp/pull/18888) |
| Q4_K, 8B | Apple M4 Max, 8 threads | 1.5–1.6× | 1.09–1.10× | [#16739](https://github.com/ggml-org/llama.cpp/pull/16739) |
| Q8_0, 8B | Apple M4 Max, 8 threads | 3.7× | 1.00× | [#18096](https://github.com/ggml-org/llama.cpp/pull/18096) |
| Q8_0, 700M | Raspberry Pi 5 (dotprod, no i8mm) | 1.2× | 0.97× | [#18096](https://github.com/ggml-org/llama.cpp/pull/18096) |

These are the figures from when each kernel was merged. They predate b12066, and none is from Locus or
from the owner's phone. Q4_K_M has no on/off figure from a phone. Combining the Q4_K result (1.5–1.7×)
with the later Q6_K and Q4_K gains (up to about 1.26× on the Exynos) suggests about 2×.

Our estimate, then: **reading a prompt takes about 2 to 2.5 times as long for Q4_K_M, Q5_K_M and Q6_K,
up to about 3.7 times for Q8_0. Generation is 0 to 10% slower, perhaps up to 20% for Q4_K_M.** The saved
KV cache (#631) means only the new part of a chat is read, so the cost falls mostly on the first message
and on long tool results. A second cost has no figure: under memory pressure Android can drop mapped
weights, and reading them back from storage slows generation. The first load may be faster, since
nothing is copied.

**Rollout.**

1. The owner records the measurements below on the phone with today's build. If `CPU_REPACK` and
   `RssAnon` don't show the weights, stop: the change isn't needed.
2. One PR with the flag, passed as `true` everywhere. It rebuilds the libraries with
   `tools/build-llama.sh`. Only `liblocusllama.so` should differ, for both ABIs, and the native-libs
   workflow has to rebuild it byte for byte, as F-Droid will. The Kotlin and the library must ship
   together, because `nativeLoad`'s signature changes.
3. On the phone, compare both settings on one Q4_K_M and one Q8_0 file: `RssAnon + VmSwap`, prompt and
   generation speed, and generation after opening a few large apps. Record it in `docs/benchmarks`.
4. If an Android 18 beta phone is available, repeat step 3 with the screen off under a role limit (#772). If
   mapped weights are re-read from storage there, don't turn the flag on for Android 18.
5. If prompts are at most about 2.5× slower and the memory drops as expected, turn it on automatically
   for models that fit only without repack, with the note on the model's screen saying that prompts are
   slower. Others keep repack.
6. Watch the user-perceived services tier in Play Console for 7 days (its evaluation window). Going back
   is a Kotlin change: pass `true` again.

**Alternatives that need no native change:** a smaller quantisation or model, or a shorter context. A
Q4_0 file isn't one of them: Q4_0 is repacked too.

### LiteRT-LM

Nothing records LiteRT-LM's CPU buffers. They are anonymous unless the runtime maps the `.litertlm`
file, and that is unverified. GPU-delegate buffers are graphics or driver memory, and whether a given
driver charges them to anonymous RSS is also unverified. Measure both on the phone (below).

## What Locus does (this change)

- **`PlayMemoryLimits`** holds the tier table above and is keyed on `totalMem`.
- **A second budget in `GgufMemory`.** `anonymousEstimate` counts the repacked share of the weights (by
  quantisation, as above), the KV cache, the compute overhead and an app baseline. `chooseContext` keeps
  the 65% rule. Among the contexts that pass it, it prefers the largest one that also stays under the
  phone's background limit, because runs can continue with the screen off in `AgentService`. If no
  context fits (the weights alone are too large), it keeps the 65% choice: a shorter context wouldn't
  make the model fit and would only hurt the user.
- **A warning, never a block.** The on-device model screens say when a model can go over the limit for
  background use, and that Android may stop screen-off and scheduled runs with it.
- **Faster unload when no screen is visible.** An idle model is unloaded 60 s after the last Locus screen
  is hidden (or after a background run ends), instead of 10 minutes after it was last used. It never
  waits longer than it would have with the app open, and when memory is short it is still 20 s. Locus
  counts its started activities for this instead of relying on `TRIM_MEMORY_UI_HIDDEN`, which Android
  doesn't send while `AgentService` runs, and which a process started for a scheduled run never gets
  because it never showed a screen. The count is seeded from `ProcessLifecycleOwner` (STARTED or not)
  rather than the process's importance, which is already foreground in `Application.onCreate` before the
  first activity, so opening Locus from the launcher and leaving it counted as still visible (#810).
- **Not while a run still uses the model (#811).** A model that is still generating is never unloaded.
  Neither is one an agent run used while that run is still going, though the model itself is not
  generating: a long tool call, a live wait for an approval or a question to the user. Each run's job
  travels with its model requests (`ModelRun`, core/llm); the on-device engines note which runs used the
  loaded model (`RunHolds`) until their jobs end. The idle time, and so the hidden minute, starts when the
  last such run ends. A scheduled run and a background helper, which outlives its parent's turn, are runs
  of their own. A parked approval is not: after its live wait the run's job ends and the chat waits, for
  up to days, with nothing running, so the minute starts when the run parks. When Android says memory is
  short the old rule stays: 20 s after the model stopped generating, even mid-run. Explicit unloads
  (Settings, deleting the model, Try GPU again, the benchmark) don't wait for runs.
- **Bitmaps.** The two process-wide bitmap caches (Mermaid diagrams and artifact snapshots) and Mermaid's
  WebView are released when the last Locus screen stops. Android doesn't send `TRIM_MEMORY_UI_HIDDEN` while
  a foreground service keeps the process running (Android 18 pages above), which is the state Play
  measures here, so Locus doesn't wait for it.
- **Diagnostics.** Settings → Diagnostics shows this process's anonymous memory (`RssAnon + VmSwap`
  from `/proc/self/status`, the same quantity Play measures) and this phone's Play limits.

Existing models keep the context they were imported with. The new budget applies to new imports and to
the size figures in the catalogue and search.

## Measurements

Phone: Samsung S25 Ultra (SM-S938B), `MemTotal` 11,379,708 kB, so the 12 GB tier: 3.25 GB foreground,
1.75 GB background. Locus 0.5.0 (versionCode 120), release build, not debuggable.

On 2026-12-22 Locus wasn't running, so `dumpsys meminfo dev.locus` had nothing to report. The phone
wasn't driven, and nothing was installed. `dumpsys procstats` (last 24 h and 7 days) records RSS only
(PSS and USS are not sampled on this build):

| State | Samples | RSS min–avg–max |
|---|---|---|
| Top (foreground) | 5 | 393–376–424 MB |
| Important background | 1 | 155 MB |
| All | 6 | 155–339–424 MB |

That is total RSS, file-backed pages included, with no model loaded. Anonymous memory is a part of it.
The app baseline in `GgufMemory` (250 MiB) is a placeholder until it is measured. An earlier snapshot
(docs/research/2026-12-opportunities.md) measured 318 MB PSS idle on a debug build.

**Not measured yet.** The owner should run this on the phone with Locus's own Diagnostics row, or over
adb:

```sh
PID=$(adb shell pidof dev.locus)
adb shell dumpsys meminfo dev.locus            # Private Dirty + SwapPss, and "TOTAL RSS"
adb shell grep -E 'RssAnon|RssFile|VmSwap' /proc/$PID/status   # exactly anonymous RSS + swap
adb shell dumpsys activity oom | grep dev.locus                 # which vitals bucket it is in
adb logcat -d | grep -E 'CPU_REPACK|model buffer size|KV buffer size|compute buffer size'
```

Record `RssAnon + VmSwap` in these states:

1. Idle, no model, in the foreground.
2. A 16K-context GGUF (e.g. a 2–4B Q4_K_M) loaded, in the foreground.
3. The same model mid-run with the screen off (`AgentService` foreground, oom_adj 200).
4. 60 s after the run ends with the screen off (the model should have been unloaded).
5. A LiteRT-LM model (CPU, then GPU) in states 2 and 3.
6. A Linux workspace command running, with and without a model. Its programs run under Locus's UID, so
   they probably count towards the Memory Limiter's per-app limit (an inference).

The llama.cpp log lines confirm the repack: `CPU_REPACK model buffer size` should be close to the file
size. Put the results in docs/benchmarks and replace the app baseline constant.

## What to watch in Play Console

- **Android vitals → Memory usage (Anonymous RSS + Swap).** Open the details page and choose the
  **7-day** view (Play's evaluation window). Look at P90 per RAM tier and per process state. The tier to
  watch is **User-perceived services**, where screen-off on-device runs land. Compare P99 with P50 per
  process name: a ratio of 3.5× or more points to a leak (Google's rule of thumb). For Locus a high
  ratio is more likely "an on-device model was loaded" than a leak, so check the RAM tiers where users
  run models.
- **Bitmap memory usage** (Android 16+), user-perceived services and background: the limit is 200 MB.
- **Crashes and ANRs**, with the new filter for out-of-memory terminations.
- **Warnings** on the vitals overview page, and email alerts (set them up).
- Data comes only from Play installs on certified devices with users who opted in. The closed test
  should give the first numbers before 2027-02-15. F-Droid and sideloaded installs never appear.

## Related

- #772: testing on-device models under Android 18's background limits. Diagnostics already records the
  Memory Limiter's kills.
- docs/design/llamacpp.md ("Memory"), docs/design/battery-thermal.md (unload timers).
