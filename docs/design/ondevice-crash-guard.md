# On-device crash guard

The Gemma models run in LiteRT-LM, in Locus's own process, through native code and, where the phone allows,
the GPU delegate. A crash there is not a Java exception: it ends the whole process. Before this guard, the
user saw Locus vanish with no word, and the next use on the GPU could do it again.

Code: `core/ondevice/.../NativeCrashGuard.kt`, `NativeGuardFiles.kt`, `AndroidExitLookup.kt`; the engine
wiring in `OnDeviceEngines` (`OnDeviceChatModel.kt`); the notice and the model page in
`feature/settings/.../ondevice/EngineStopNoticeViewModel.kt` and `OnDeviceDetailScreen.kt`.

## How it works

1. **A marker before every native step.** Before Locus calls into LiteRT-LM it writes a small file
   (`files/ondevice-guard/native-step`) naming the model, the backend (GPU or CPU), the step and the
   process id. The steps are:
   - **load**: creating and initialising the engine, once per backend tried (GPU, then CPU);
   - **reply**: the whole turn, from building or reusing the conversation through decoding to closing it;
   - **close**: closing the live conversation and the engine, on unload, idle, a model switch or a
     benchmark. A fork's GPU tests showed close can die too, so it is guarded like a load;
   - the benchmark counts as a load (it loads, decodes and closes in one native call).

   The marker goes when the step returns or throws. Writes are synchronous plain-file writes (written beside
   the target and renamed), so the marker is on disk before the native call that could crash.
2. **At the next start.** The first time the guard is used in a process (the app-wide notice host reads it
   at launch, and the first engine step does too, before writing its own marker) it reads any marker left
   behind, saves what it meant, and only then deletes it (a death in between reads it again). One left behind means the process ended inside native code.
3. **Asking Android why.** `ActivityManager.getHistoricalProcessExitReasons(package, pid, 1)` (API 30+)
   gives the exit record of exactly that process. A record older than the marker is a different process
   that had the same id, and doesn't count.

   | Exit record | Read as | On the GPU | On the CPU |
   |---|---|---|---|
   | `REASON_CRASH_NATIVE`; `REASON_SIGNALED` with SIGSEGV, SIGABRT, SIGBUS, SIGILL, SIGFPE or SIGTRAP | native crash | GPU off for that model at once, notice | notice |
   | `REASON_LOW_MEMORY`, `REASON_EXCESSIVE_RESOURCE_USAGE`; Android 17's Memory Limiter (see below) | memory | notice; GPU off the second time in a row | notice |
   | no record (Android 8–10, none kept, a flat battery), or a bare SIGKILL (the kernel's OOM killer or a vendor's task killer) | unknown | load or close: GPU off at once, notice. Reply: counted silently, GPU off and notice the second time in a row | nothing |
   | anything else: the user swiped Locus away or force-stopped it, an update, a Java crash (CrashRecorder has it), an ANR (the engine runs off the main thread), SIGTERM, `REASON_OTHER` without the Memory Limiter in its description, `REASON_ANOMALY` (18) | not the engine | nothing | nothing |

   **Android 17's Memory Limiter** kills an app that goes over its per-app memory limit (set from the
   phone's total memory), after first swapping its pages to zRAM. Its record has two shapes, and both read as
   memory (`isMemoryLimiterExit`, which reads `getDescription()` as well as the reason):
   - Android 17 QPR2 (API 37.2) and later: `REASON_MEMORY_LIMITER` (17). compileSdk 37 doesn't have the
     constant yet, so the code uses the number;
   - Android 17.0 and QPR1 (API 37.0, 37.1): `REASON_OTHER` (13) with `MemoryLimiter:AnonSwap` in the
     description. Android doesn't promise the description's format, so only the `MemoryLimiter` token is
     matched (case-sensitive), and a null description never matches.

   Sources, read 2026-12-20: the `ApplicationExitInfo` reference
   (developer.android.com/reference/android/app/ApplicationExitInfo), Android 17's behaviour changes for all
   apps, "App memory limits" (developer.android.com/about/versions/17/behavior-changes-all), and the
   Android Developers Blog, 2026-08-19 (android-developers.googleblog.com/2026/08/app-broader-memory-limits.html).
   On a phone: `adb shell am memory-limiter manual <pid> <MB>`.

   "In a row" means no step of that model finished in between: any load, reply or close of the model that
   returns (or throws) clears the count (`gpu-strikes.<model>` in the state file). The reasons:
   - a reply lasts minutes, and below Android 11 every death looks the same, so one unexplained death in a
     reply (most likely a swipe-away or a low-memory kill in the background) must not cost the GPU; two in
     a row without a finished step in between is a pattern;
   - a load or close takes seconds, so an unexplained death right there is most likely the engine;
   - after a memory kill GPU stays on the first time because the GPU uses less of the phone's memory than
     CPU (the Gemma model cards: about 0.7 GB of CPU memory on GPU against 1.7–3.3 GB on CPU). If the GPU
     load is killed again, trying it on every use would kill Locus on every use, so the second time it
     goes to CPU, which is at least a different path; the notice suggests a smaller model.

   GPU off is one tap to undo.
4. **What the user sees.**
   - Once, at the next launch, over any screen: "Locus closed unexpectedly", what it was doing ("while
     loading Gemma 4 E2B on the GPU"), why if Android said, and what Locus did. With GPU turned off, a link
     to Settings → Models → On-device models. Kept until dismissed, so a launch that is killed again before
     the user sees it doesn't lose it.
   - On the model's page (Settings → Models → On-device models → the model) while GPU is off: a caution
     banner, "GPU is off for this model", saying when and in which step, with **Try GPU again**. The engine
     line reads "Running on CPU (GPU off after it closed Locus)" instead of a GPU error.
   - Try GPU again clears the block (and its notice). If the model is loaded on CPU and idle it is unloaded,
     so the next reply loads it on the GPU; if it is replying, it switches at the next load.
5. **Never a crash loop.** The marker is consumed before anything else can write one, so a second start
   never reads the same crash twice, and a crash on the GPU sends every later load of that model straight to
   CPU. Nothing loads a model at launch on its own; a scheduled run or an interrupted run continued by the
   user loads it like any reply, so it goes to CPU too. A crash on the CPU is only told: there is no slower
   backend to fall back to, and the notice suggests restarting the phone or a smaller model.

Android's own record of the exit also goes to Settings → About & privacy → Diagnostics, as before
(`recordExitsSinceLastStart`), with Android's description and whether Locus was in the foreground. A
Memory Limiter kill is listed there in both shapes, titled "Closed by Android: over its memory limit".

### Known limits

- A native crash in another library of the same process while a LiteRT step runs is blamed on the engine.
  Nothing else in Locus's process runs heavy native code at the same time (the WebView renderer and the
  Linux workspace are separate processes, and only one on-device engine is loaded at a time); the result is
  CPU for that model, one tap to undo.
- After a cancelled reply (the user's Stop, or the stop at critical heat, which ends the stream without
  waiting for LiteRT's callback) LiteRT-LM may still be decoding on its own thread when the marker goes
  (`cancelProcess` is asynchronous). A crash in that window isn't caught, or is blamed on the next step.
- No device test yet forces a real GPU native crash. The JVM tests drive the guard with a fake engine that
  "crashes" by entering a step and never leaving it, and a fake exit history.

## GGUF models (llama.cpp)

They run on the CPU only (GPU offload is deferred: docs/design/llamacpp.md, "GPU offload"), so there is no backend to fall back to; the
GPU-specific risk doesn't apply. Their loads already have their own marker (`files/gguf/loading`), which
marks the model "the last load didn't finish" (docs/design/llamacpp.md). If GPU offload is ever built it should
use this guard around its load, reply and free.

## A separate process for the engine: not now

Android can run a service in its own process (`android:process=":engine"` on a `<service>`), and a native
crash there would end only that process: Locus would get a binder death and could retry on CPU at once,
with no restart at all. It needs no new dependency (a bound service with AIDL or `Messenger`). It isn't
done, because the cost is large and this guard already covers the user-visible harm:

- **Everything crosses Binder.** Requests (system prompt, history, tool schemas, image paths), streamed
  tokens, tool calls, cancel, heat stop, speed numbers and the engine status would all become IPC, with
  Binder's 1 MB transaction buffer shared by the process. The conversation reuse that makes agent steps fast
  (only the new message is prefilled) would have to live in the engine process and be mirrored.
- **A second app instance.** The other process runs `Application.onCreate` and its own Hilt graph:
  `LocusStartup` work, WorkManager, DataStore. DataStore must never have two instances for one file, and
  across processes needs `MultiProcessDataStoreFactory` for every file both touch
  (developer.android.com/topic/libraries/architecture/datastore, "Use DataStore correctly" and
  "multi-process"), so the engine process would need a startup path that touches none of it.
- **Memory.** A second ART process costs tens of MB of its own on phones where Gemma already sits near the
  limit (docs/design/battery-thermal.md, MemoryGate).
- **LiteRT-LM** documents nothing about running in a separate process; its Android guide shows the engine
  used in the app's own process.

Worth revisiting if the guard shows GPU crashes in the middle of replies are common, since those still cost
the user a restart.
