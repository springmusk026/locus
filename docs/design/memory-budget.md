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
- Memory Limiter (Android 17, a separate mechanism): https://source.android.com/docs/core/perf/memory-limiter

## What Play measures

**Metric: memory usage (anonymous RSS + swap).** This is the app's pages that no file backs, both
resident and swapped to zRAM: the Java/Kotlin heap, native `malloc`, thread stacks, anonymous `mmap`,
and software `Bitmap` pixels (which live on the native heap). In Google's words, it "excludes files
stored on the device, such as code or assets". The OS can drop clean file-backed pages under pressure.
It can't drop anonymous pages; it can only compress them, and compressed pages still count.

What doesn't count:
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

## What this means for Locus's engines

### llama.cpp (GGUF): the weights are mostly anonymous

Locus loads GGUF files with `LLAMA_LOAD_MODE_MMAP` (`locus_llama.cpp`), and the old docs took that to
mean the weights were file-backed. **That is wrong on phones.** At the pinned tag b12066,
`ggml/src/ggml-cpu/repack.cpp` (`ggml_repack_get_optimal_repack_type`) repacks matmul weights into the
`CPU_REPACK` extra buffer for these types on any arm64 CPU with NEON and dotprod or i8mm: Q4_0, Q4_K,
Q5_K, Q6_K, Q8_0, IQ4_NL, Q2_K and MXFP4. That buffer is ordinary anonymous memory.
`llama_model_params.use_extra_bufts` defaults to true, and Locus doesn't change it. Almost every
quantisation people download (Q4_K_M, Q5_K_M, Q6_K, Q8_0, Q4_0) is therefore copied out of the mmap
into anonymous memory. The token embedding (`get_rows`, not matmul) stays mapped.

So a GGUF's anonymous footprint is roughly:

    file size (repacked weights) + KV cache + compute buffers + the app itself

A 2.5 GB Q4_K_M 4B model already exceeds the 1.75 GB background limit on a 12 GB phone, before any
KV cache. A 1–1.3 GB 1–2B model at 4–8K fits the 8 GB tier's 1.5 GB only barely.

**Proposal for the owner (native change, not done here):** pass `use_extra_bufts = false` when the
budget says the repacked footprint wouldn't fit the background limit. Weights would then stay
file-backed (Android can reclaim them) at the cost of slower prompt processing. This needs a
`nativeLoad` parameter and a rebuild of the prebuilt `.so` files with `tools/build-llama.sh`, which
must stay byte-reproducible for F-Droid. It needs no new dependency. Before choosing, measure the speed
cost on the phone (`docs/benchmarks`). The other option is a Q4_0 file without repack, which runs the
plain NEON kernels.

### LiteRT-LM

Nothing records LiteRT-LM's CPU buffers. They are anonymous unless the runtime maps the `.litertlm`
file, and that is unverified. GPU-delegate buffers are graphics or driver memory, and whether a given
driver charges them to anonymous RSS is also unverified. Measure both on the phone (below).

## What Locus does (this change)

- **`PlayMemoryLimits`** holds the tier table above and is keyed on `totalMem`.
- **A second budget in `GgufMemory`.** `anonymousEstimate` counts the repacked weights, the KV cache,
  the compute overhead and an app baseline. `chooseContext` keeps the 65% rule. Among the contexts that
  pass it, it prefers the largest one that also stays under the phone's background limit, because runs
  can continue with the screen off in `AgentService`. If no context fits (the weights alone are too
  large), it keeps the 65% choice: a shorter context wouldn't make the model fit and would only hurt
  the user.
- **A warning, never a block.** The on-device model screens say when a model can use more memory than
  Play expects in the background, and that screen-off and scheduled runs with it may be stopped.
- **Faster unload when the UI is hidden.** `TRIM_MEMORY_UI_HIDDEN` marks the UI as hidden. An idle
  model is then unloaded after 60 s instead of 10 minutes (20 s when memory is short, as before). A
  model that is still generating is never unloaded mid-run.
- **Bitmaps.** In-memory bitmap caches are cleared at `TRIM_MEMORY_UI_HIDDEN`; the Mermaid cache
  already was.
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

- Android 17's Memory Limiter (a cgroup limit per UID by visibility and tier, a separate mechanism that
  kills rather than ranks) is tracked separately. Diagnostics already records its kills.
- docs/design/llamacpp.md ("Memory"), docs/design/battery-thermal.md (unload timers).
