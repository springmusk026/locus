# GGUF models with llama.cpp

Roadmap item: "More local models: llama.cpp for GGUF models" (Phase 4, "Fully local models").
Locus already runs Gemma 4 on the phone through LiteRT-LM (`core/ondevice`). This adds any GGUF file
the user brings, run by llama.cpp, as a second kind of on-device model behind the same `ON_DEVICE`
provider. Sources were read on 2026-11-03.

## Decision

- **llama.cpp built from source, pinned to tag `b12066`** (commit `713319e2`, 2026-11-03, MIT), by
  `tools/build-llama.sh`. It follows the proot pattern (#161): the script builds the libraries, they
  are committed in `core/ondevice/src/main/jniLibs/<abi>/`, the **Native libs** workflow rebuilds
  them on a clean Linux runner and fails if they differ, and the F-Droid recipe deletes and rebuilds
  them.
- **Our own JNI bridge** (`core/ondevice/src/main/cpp/locus_llama.cpp`, about 500 lines), not an
  existing Android binding. The bridge uses llama.cpp's `common/chat.h`, the code llama-server runs,
  for chat templates, tool-call grammars and reply parsing.
- **CPU only in v1**, with ggml's runtime-selected CPU variants for arm64 (`GGML_CPU_ALL_VARIANTS`).
  No Vulkan or OpenCL yet, and no KleidiAI.
- **Four ways to get a model** ([Getting models](#getting-models)): a recommended list pinned to
  exact files, Hugging Face search, a pasted URL, and the system file picker. Every file ends up in
  app storage, checked the same way.
- **Tool calling when the model's template declares tools and it has at least 1B parameters.**
  Otherwise the model is marked **chat only**, and capability negotiation treats it as a model
  without tool calling. Chats started on it declare no tools (docs/design/model-capabilities.md,
  "Small models and tools").

## How to embed llama.cpp

### Options

| Option | Licence | Tool calling | F-Droid | Notes |
|---|---|---|---|---|
| llama.cpp's own Android sample, `examples/llama.android/lib` ("Arm AI Chat", the "Arm's Kotlin binding" in the roadmap) | MIT (llama.cpp's [LICENSE](https://github.com/ggml-org/llama.cpp/blob/master/LICENSE)) | **No**: `ai_chat.cpp` formats with `use_jinja = false` and keeps its own message list; no tools | Builds from source with Gradle's CMake | Not published to Maven; `minSdk = 33` (Locus: 26); its Gradle CMake build compiles llama.cpp on every build |
| Third-party bindings on Maven Central: llmedge (`io.github.aatricks:llmedge`), Llamatik (`com.llamatik:library`), ffmpegkit-maintained llama-android (wraps b9878), kotlinllamacpp (alpha) ([llmedge](https://awesome.ecosyste.ms/projects/github.com%2Faatricks%2Fllmedge), [Llamatik](https://dev.to/ferranpons/how-to-run-llms-offline-on-android-using-kotlin-407g), [llama-android wiki](https://github.com/ffmpegkit-maintained/llama-android/wiki), [kotlinllamacpp](https://github.com/ljcamargo/kotlinllamacpp)) | Various | Only llmedge documents tool calling | Prebuilt AARs: F-Droid would have to rebuild each from its own sources and pins | Each pins its own, older llama.cpp. Upstream changes chat templates and parsers almost daily (the tag here is `b12066`; llama-android wraps `b9878`) |
| **Build llama.cpp ourselves, with a small JNI bridge** | MIT | **Yes**, via `common/chat.h`: Jinja templates from the GGUF, lazy GBNF grammar per tool call, PEG parser | Rebuilt from source like proot | Chosen |

A git submodule was rejected because the build script can't verify a submodule's commit the way a
pinned tarball hash or a srclib commit check can. Upstream's own Android guide
([docs/android.md](https://github.com/ggml-org/llama.cpp/blob/b12066/docs/android.md)) also builds
with the NDK through CMake (`GGML_NATIVE=OFF`, `GGML_LLAMAFILE=OFF`, `LLAMA_OPENSSL=OFF`).

### Build

`tools/build-llama.sh` takes the source from one of two places:

- **The release tarball**, checked against a pinned SHA-256 (`f7ee7615…`). Releases are tagged
  several times a day ([releases](https://github.com/ggml-org/llama.cpp/releases)).
- **An F-Droid srclib checkout** (`LLAMA_SRC`). The script checks the checkout is at the pinned commit.

It then configures `core/ondevice/src/main/cpp/CMakeLists.txt` for each ABI (arm64-v8a, x86_64)
with NDK r29 (`29.0.14206865`, the NDK proot and the terminal use):

- **`BUILD_SHARED_LIBS=ON` with `GGML_BACKEND_DL=ON`**: ggml's CPU backend is built as variants that
  load at run time.
- **`GGML_CPU_ALL_VARIANTS=ON`**: for Android arm64, ggml builds `armv8.0`, `armv8.2` (+dotprod,
  ±fp16), `armv8.6` (+i8mm), `armv9.0` (+SVE2) and `armv9.2` (+SME) variants
  (`ggml/src/CMakeLists.txt`); the script drops one duplicate ([CPU variants](#cpu-variants)). `ggml_backend_load_all_from_path(nativeLibraryDir)` loads the best
  one the CPU supports, so a 2018 Cortex-A53 phone and a 2026 phone with SME2 both get their fastest
  kernels. x86_64 (emulators, Chromebooks) gets one SSE4.2 build instead: its 14
  variants would add 20 MB for devices that barely run Locus. The APK already extracts native libraries (`useLegacyPackaging = true`, for proot), which
  this needs.
- **`common` linked statically into `liblocusllama.so` with `--gc-sections`**: unused parts (argument
  parsing, downloads, the HTTP client) are dropped, which saved 3.6 MB on arm64. `ANDROID_STL=c++_shared`,
  because the libraries pass C++ exceptions and objects between them; the NDK's `libc++_shared.so`
  ships with them.
- **`GGML_OPENMP=OFF`**: ggml's own thread pool is used. **`GGML_CPU_KLEIDIAI=OFF`**: see below.
- **16 KB pages**: `-z max-page-size=16384`. The script checks every `LOAD` segment.

| Library (arm64-v8a, stripped) | Bytes |
|---|---|
| `liblocusllama.so` (bridge + llama.cpp `common`) | 2,258,736 |
| `libllama.so` | 3,911,200 |
| `libggml-base.so`, `libggml.so` | 829,720 |
| `libggml-cpu-android_*.so` (6 variants) | 5,361,192 |
| `libc++_shared.so` (from the NDK) | 1,373,744 |
| **Total** | **≈13.7 MB** uncompressed |

APK impact is in [APK size](#apk-size) below.

### CPU variants

What each arm64 variant needs, from `ggml/src/CMakeLists.txt` and `ggml-cpu/arch/arm/cpu-feats.cpp`
at `b12066`. At load ggml scores every `libggml-cpu-*.so` in the folder: a variant scores 0 when the
CPU lacks one of its features, otherwise higher the more it uses, and the best one wins. The SoC
examples are typical, not measured.

| Variant | Needs | Typical CPUs | Shipped |
|---|---|---|---|
| `android_armv8.0_1` | nothing (the fallback) | Cortex-A53/A73 phones | yes |
| `android_armv8.2_1` | dotprod | dotprod without fp16 vector arithmetic | yes |
| `android_armv8.2_2` | dotprod, fp16 | Cortex-A55/A76/A78 | yes |
| `android_armv8.6_1` | + i8mm | i8mm without SVE exposed | yes |
| `android_armv9.0_1` | + SVE2 | Armv9 cores with SVE2 | yes |
| `android_armv9.2_1` | + SVE, SME (no SVE2 check) | none: see below | **no** |
| `android_armv9.2_2` | + SVE, SVE2, SME | Armv9.2 cores with SME | yes |

`android_armv9.2_1` is dropped by `tools/build-llama.sh` (since 2026-12-19). The SME variants are
compiled with `-march=armv9.2-a`, which turns on SVE2, so it compiles to the same code as
`android_armv9.0_1`: the two files differ in 38 bytes (the name and the score check). Its score check
asks for SVE and SME but not SVE2, so the only CPU that would pick it over `android_armv9.0_1` or
`android_armv9.2_2` has SME and SVE without SVE2, and there it could run SVE2 instructions. Without
it, such a CPU gets `android_armv8.6_1`. It saved 373,763 bytes of APK (906,168 installed).

The others stay: each is the best fit for a real class of CPUs and the only one with its exact
feature set, and none duplicates another (each pair differs in over 400 KB). Dropping one would only
move its CPUs to a slower variant to save about 0.36 MB each.

### arm64 CPU features and GPU offload

- **dotprod / i8mm / SVE / SME**: covered by the CPU variants above. `llama_print_system_info()` is
  logged at load (`LocusOnDevice`). It reports, for example, `DOTPROD = 1 | MATMUL_INT8 = 1 | SME = 1`.
- **KleidiAI** (Arm's micro-kernels, [build.md § Arm KleidiAI](https://github.com/ggml-org/llama.cpp/blob/b12066/docs/build.md#arm-kleidiai)):
  ggml's CMake downloads the KleidiAI tarball at configure time (`FetchContent`, checked only by MD5),
  and F-Droid's build is offline after the srclib fetch. Left for a follow-up: KleidiAI would become
  a second srclib, and its gain would be measured on the phone first.
- **GPU offload (OpenCL, Vulkan)**: not built. Researched on 2026-12-19 for #327; see
  [GPU offload](#gpu-offload) below. LiteRT-LM remains the GPU path for its own models.

### GPU offload

**Decision (2026-12-19): not built. Deferred, with the conditions to reopen it below.** `n_gpu_layers`
stays 0. Issue #327 asked for "optional OpenCL or Vulkan offload behind a capability check" that "falls
back cleanly on unsupported devices". The evidence below doesn't support a reliable net gain on common
recent phones, and the worst failure is wrong output with no error, which no fallback can catch.

The questions: which phone GPUs get faster prompt reading or generation than the CPU with llama.cpp,
what breaks, what it costs to build and ship. Sources are dated. "Still holds" is judged against the
pinned tag `b12066` (2026-11-03) and upstream on 2026-12-19 (Termux ships upstream `1.2.0`).

#### Speed against the CPU

| Phone GPU, backend | Model | Prompt (t/s) GPU / CPU | Generation (t/s) GPU / CPU | Source, date | Still holds? |
|---|---|---|---|---|---|
| Adreno 740 (8 Gen 2), OpenCL | Qwen2.5 0.5B Q4_0 | 212 / 76 | **20 / 46** | llama-bench by a user in [#12462](https://github.com/ggml-org/llama.cpp/issues/12462), 2025-03 | Likely (no Adreno 740 kernel work since that we found); old build |
| Adreno 730 (8 Gen 1), OpenCL | Qwen2.5 0.5B Q4_K_M | 1,180-token prompt + 24 tokens: **16.4 s GPU vs 12.5 s CPU**; first load 26.3 s compiling kernels | | Another app's measured issue, [kggml #245](https://github.com/donfuldauer/kggml/issues/245), 2026-12-04 | Yes (recent) |
| Adreno 830 (8 Elite), OpenCL | Llama 2 7B Q4_0 | 155 / no CPU figure | 15 / no CPU figure | Qualcomm's own slides, [IWOCL 2025](https://www.iwocl.org/wp-content/uploads/iwocl-2025-hongqiang-wang-lamacpp-backend-update.pdf) p.14, 2025-04 | Vendor numbers, Q4_0 only, no CPU baseline |
| 8 Elite CPU (OnePlus 13), 6 threads | Llama 2 7B Q4_0 | not given | 12.5–13.2 | [Hugging Face model card](https://huggingface.co/imi2/llama-2-7b-chat-pure-Q4_0-gguf), undated | Low confidence: build and backend not stated |
| Adreno 740, Vulkan | Qwen3.5 2B Q4_K | "reading is also a lot worse" | **6–10, "slower than CPU"** | [#20603](https://github.com/ggml-org/llama.cpp/issues/20603), 2026-03 | Unknown; closed as stale, not fixed |
| Adreno and Mali, Vulkan | various | CPU 1.5–1.7 s vs Vulkan 24–25 s for the same reply | | [Discussion #9464](https://github.com/ggml-org/llama.cpp/discussions/9464), 2024-09; a contributor in [#12462](https://github.com/ggml-org/llama.cpp/issues/12462): "in Android, Vulkan usually slower than CPU" (2025-03) | Old; the 2026 reports below say the same |
| Adreno 740, OpenCL, upstream after the pin | Qwen3-4B Q4_0 | pp128 40 | 11.2 (after a fix; 1.8 for the four weeks before it) | [#34339](https://github.com/ggml-org/llama.cpp/pull/34339), 2026-12-11 | Upstream only; no CPU figure |
| Adreno 840, OpenCL, upstream after the pin | Qwen3-4B Q4_K_M | 176 / no CPU figure | | [#34528](https://github.com/ggml-org/llama.cpp/pull/34528), 2026-12-17 | Upstream only |

Xclipse (Exynos in Galaxy S phones): no benchmark. One user reported Vulkan working on a Galaxy S24+
(Xclipse 940) with "excellent" speed but so much more RAM that the phone swapped
([#7351](https://github.com/ggml-org/llama.cpp/issues/7351), 2024-05, no numbers). Searches of
llama.cpp's issues and pull requests and of the web on 2026-12-19 found nothing newer with numbers.
LiteRT-LM's own GPU path fails to start on the S26's Xclipse 960
([LiteRT-LM #2114](https://github.com/google-ai-edge/LiteRT-LM/issues/2114), open since 2026-04).

Read across sources: OpenCL's prompt-reading gain on Adreno comes from one independent short
benchmark (2.8× for a 0.5B model on the 8 Gen 2); Qualcomm's own numbers are high but have no CPU
baseline, and the one independent end-to-end test with a long prompt (S22+, 1,180 tokens) was slower
on the GPU. Generation is the same or slower: 2.3× slower on the 8 Gen 2, and Qualcomm's 15 t/s for a
7B on the 8 Elite is within about 20% of a CPU figure from a different 8 Elite phone (OnePlus 13,
build unknown). Generation is memory-bound, and the GPU and CPU share the same memory. With the KV cache
from #631, reopened chats no longer re-read the transcript, so the prompt reading that GPUs speed up
is mostly the new turn. Vulkan has no measured Android phone where it beats the CPU.

#### Correctness and crashes (2026)

| GPU | Problem | Source | State on 2026-12-19 |
|---|---|---|---|
| Adreno 830 (8 Elite), 650 | `vkCreateComputePipelines` fails for `mul_mat_vec_q4_k`; the **same GLSL compiled by a newer NDK `glslc` fails, the older one works**. The ggml-vulkan maintainer: Qualcomm drivers "have a number of bugs in the shader compiler" | [#28635](https://github.com/ggml-org/llama.cpp/issues/28635) | Open; reproduced again 2026-11-09 and 2026-12-11 |
| Adreno 840 (8 Elite Gen 5) | Quantized `MUL_MAT` gives **wrong results** (q4_0 … q6_K); a Q4_K model writes garbage with `-ngl 99`, coherent on CPU. No error | [#30654](https://github.com/ggml-org/llama.cpp/issues/30654) | Closed as not planned (stale), 2026-12-02 |
| Adreno 830 | Aborts with no message on any `-ngl ≥ 1`; traced to a missing driver component in that setup | [#29786](https://github.com/ggml-org/llama.cpp/issues/29786) | Closed 2026-10 (environment) |
| Adreno 740 | SIGSEGV binding a null pipeline after the driver fails to link a shader | [#19746](https://github.com/ggml-org/llama.cpp/issues/19746) | Closed 2026-02 |
| Mali-G715 (Pixel 10a) | Vulkan **hangs when the app is in the background or the screen is off** during a long prompt; ART then aborts the process | [#23359](https://github.com/ggml-org/llama.cpp/issues/23359) | Closed as not planned (stale), 2026-07 |
| Mali-G925 (Dimensity 9400) | All-NaN logits for Qwen3.5 prompts | [#26921](https://github.com/ggml-org/llama.cpp/issues/26921) | Fixed 2026-08 (before `b12066`) |
| Adreno X2 (Windows), OpenCL | A driver update made generation **7× slower** (26.8 → 3.6 t/s) with no error | [#31960](https://github.com/ggml-org/llama.cpp/issues/31960) | Upstream turned those quirks off by default on 2026-11-25 ([#33013](https://github.com/ggml-org/llama.cpp/pull/33013)). Laptop; that the same compiler family reaches Adreno 850 phones is our inference |
| Adreno 6xx phones, OpenCL | "likely not supported due to the outdated driver and compiler" | [OPENCL.md at b12066](https://github.com/ggml-org/llama.cpp/blob/b12066/docs/backend/OPENCL.md) | Upstream's own statement |

Two failure types matter most: wrong output (Adreno 840) and silent slowdowns (driver updates and
upstream regressions) can't be caught by an init check or a crash marker: the user just gets garbage or a slower
chat. And Locus generates in a foreground service, often with the screen off, which is the case that
hangs Mali (llama.cpp #23359).

The OpenCL backend is also moving fast. Between the pin (2026-11-03) and 2026-12-19 upstream merged
at least 60 commits touching the OpenCL backend, among them: a change that cut Adreno 740 generation about 6× for four weeks
until its fix ([#34339](https://github.com/ggml-org/llama.cpp/pull/34339)); pinning the driver's
threads to fast cores, which took Adreno 850 generation from 8.6 to 59.6 t/s for Llama 3.2 1B
([#26437](https://github.com/ggml-org/llama.cpp/pull/26437), 2026-12-09, not in `b12066`); and a
flash-attention fix for Adreno 7xx ([#34836](https://github.com/ggml-org/llama.cpp/pull/34836)).
So numbers measured on the pin say little about upstream, and the reverse.

#### Build and size cost

- **Vulkan**: `ggml-vulkan`'s CMake needs `find_package(Vulkan COMPONENTS glslc)` and
  `find_package(SPIRV-Headers CONFIG)` ([CMakeLists at b12066](https://github.com/ggml-org/llama.cpp/blob/b12066/ggml/src/ggml-vulkan/CMakeLists.txt)).
  NDK r29 has `glslc` (`shader-tools/`) and the C headers (`vulkan_core.h`), but not `vulkan.hpp`, and no
  SPIRV-Headers CMake package: a copy of the headers sits only inside the NDK's shaderc sources
  (`sources/third_party/shaderc/third_party/spirv-tools/external/spirv-headers`), not as the
  `find_package(SPIRV-Headers CONFIG)` target ggml asks for (checked in the local NDK). That is two new pinned sources and two F-Droid srclibs.
  The shaders are compiled with the NDK's `glslc`, which is the exact variable #28635 points at.
- **OpenCL**: needs Khronos's OpenCL headers and ICD loader (not in the NDK;
  [build.md § OpenCL/Android](https://github.com/ggml-org/llama.cpp/blob/b12066/docs/build.md#android-1)),
  another two pinned sources. Since Android 12 an app reaches the vendor's `libOpenCL.so` only if
  the manifest declares `<uses-native-library android:name="libOpenCL.so" android:required="false"/>`.
  Upstream master now turns on and downloads Qualcomm's closed-source Adreno kernel library at configure
  time by default (`GGML_OPENCL_USE_ADRENO_BIN_KERNELS`, own licence); an F-Droid build would have to
  switch it off.
- **Size** (Termux's aarch64 `1.2.0` packages, the closest public build): Vulkan backend ≈9.6 MB
  installed, OpenCL ≈4.3 MB. Both would be added to every arm64 install, including the many phones
  where Auto would turn them off.
- **Coverage**: OpenCL is Adreno-only. Mali (Pixel Tensor, Dimensity) and Xclipse (Exynos Galaxy S)
  would only have Vulkan, the backend with no measured win and the open bugs above.

#### Confidence

| Conclusion | Confidence | Why |
|---|---|---|
| Vulkan is no faster than the CPU on phones and has open correctness bugs on current Adreno | High | Several independent reports 2024–2026, the maintainer's own comment, upstream's docs |
| OpenCL reads short prompts faster on Adreno 7xx/8xx | Low–medium | One independent 0.5B benchmark (2.8×) and Qualcomm's numbers without a CPU baseline; the only independent long-prompt test was slower on the GPU |
| OpenCL generation is no faster, sometimes much slower | Medium | Two independent measurements (8 Gen 2, 8 Gen 1) and Qualcomm's 7B figure against a CPU figure of unknown build |
| Xclipse behaviour | Unknown | No data at all |

#### What would reopen it

1. On a llama.cpp tag that has the December 2026 Adreno fixes above: a same-phone `llama-bench` on
   the owner's phone and one Adreno 8xx, CPU against OpenCL, for the
   recommended GGUF models in their recommended quants, with a 1–2k token prompt, plus the first-load
   compile time. Offload only if both the time to first token and generation improve.
2. llama.cpp #28635 and the Adreno 840 wrong-result bug fixed upstream, or a per-op self-test at load that
   compares a small `MUL_MAT` against the CPU and refuses the GPU when it differs.
3. The owner's yes for the new pinned sources (Vulkan-Hpp and SPIRV-Headers, or the OpenCL headers and
   ICD loader) and the manifest entry.

Until then the faster paths are on the CPU side: KleidiAI (SME2 on new Arm cores; Arm reports about
1.5× on one core, [Arm learning path](https://learn.arm.com/learning-paths/mobile-graphics-and-gaming/performance_llama_cpp_sme2/run_llm/),
undated, single-thread only), and the KV cache and quant choice already shipped in #631 and #636.

### APK size

One `assembleDebug` arm64-v8a APK built from this branch, compared with `main`:
see the PR description for the measured numbers. Native libraries are stored compressed, because
`useLegacyPackaging = true` extracts them at install. So the download grows by the compressed size,
and the installed size by the uncompressed ≈13.7 MB. `tools/apk_size.py <apk>` prints the breakdown. The x86_64 libraries total ≈9.9 MB.

### Reproducible and from source on F-Droid

These are the same measures as for `libtermux.so` and proot (docs/FDROID.md, "What wasn't
reproducible"):

- The source is copied without `.git`, so the tarball and the srclib build the same tree.
- llama.cpp's build info is fixed from the pinned tag and commit, not read from git. The compiler and
  host strings are left empty: they differ between macOS and Linux.
- `-ffile-prefix-map` maps the checkout and the NDK paths. The script fails if a library still
  contains the build path.
- `-Wl,--build-id=none`, and `llvm-strip` and `llvm-objcopy --remove-section .comment`. The script
  fails on a build ID. The one exception is the NDK's own prebuilt `libc++_shared.so`, which is the
  same file on every host.
- The **Native libs** workflow has a `llama` job. It deletes the committed libraries, runs the script
  on `ubuntu-latest` and fails if anything differs. On 2026-11-03 the 18 files built on macOS
  matched its Linux rebuild byte for byte, once one leak was fixed: ggml asks git for "the" commit
  from its source folder, and git found Locus's own repository there, so the script now sets
  `GIT_CEILING_DIRECTORIES`. Should a rebuild ever differ, commit the job's `llama-jniLibs` artifact.

The F-Droid recipe gets a `llama-cpp` srclib at the pinned commit. `rm` deletes
`core/ondevice/src/main/jniLibs/*/lib*.so`, and `build` also runs
`LLAMA_SRC=$$llama-cpp$$ ../tools/build-llama.sh`. `sudo` installs `cmake` and `ninja-build`.
See docs/FDROID.md.

## Tool calling

### How llama.cpp does it

`common_chat_templates_init(model)` reads `tokenizer.chat_template` from the GGUF and parses it with
llama.cpp's own Jinja engine. For each request, `common_chat_session` (`common/chat.h`) does four
things, the same steps llama-server takes for `/v1/chat/completions`:

1. It renders the OpenAI-style messages and tools through the template. `common_chat_msgs_parse_oaicompat`
   and `common_chat_tools_parse_oaicompat` read them, so Locus sends plain OpenAI JSON (`GgufWire`).
2. It picks a format. The formats are a dedicated handler for known families (Gemma 4, MiniMax) or a
   PEG parser derived by rendering the template with and without a tool call (`peg-native`).
3. It builds a **lazy GBNF grammar** with trigger words. Sampling is free until the model starts a
   tool call (`<tool_call>`, `[TOOL_CALLS]`, …). From then on, the call is constrained to the tool's
   JSON schema (`json-schema-to-grammar`), so arguments are valid JSON for that schema.
4. It parses the output, incrementally (`feed`) and at the end (`finish`), into content, reasoning
   and tool calls.

The bridge streams the parsed content and reasoning as they grow. Each tool call's name is announced
once the call is known. Special tokens are rendered only when the parser needs them (the preserved
tokens), as llama-server does.

A template's extra stop strings (`<|im_end|>`, `<end_of_turn>`) can arrive over several tokens. The
bridge holds back the tokens whose text could be the start of one, and only feeds the parser once
the next tokens show they aren't, so no fragment (`<|im_`) is ever streamed or kept. Only the held
text, never longer than the longest stop string plus a token, is searched, so a token costs the same
however long the reply is (`stop_strings.h`; `core/ondevice/src/test/cpp/stop_strings_test.cpp` runs
with any C++17 compiler, outside Gradle).

### Call ids and parallel calls (#587)

Some templates check what the history looks like. Mistral Nemo's raises unless every tool-call id is exactly nine
letters or digits; Llama 3.2's raises on a reply with more than one call ("This model only supports single tool-calls
at once!"). Either way the first call works and every later request of the chat fails to render.

- Ids: Locus makes up nine-letter ids for on-device calls (`CallIds.alnumReplyPrefix`: seven random, then two for the
  call's number), and `GgufWire` sends any older id (`call_1`, a cloud model's `toolu_…` after a switch) as a nine-letter
  stand-in, the same for the call and its result (`WireIds.mistral`). Nine letters or digits fit every bundled template.
- Parallel calls: llama.cpp detects whether the template renders two calls in one reply
  (`caps.supports_parallel_tool_calls` in `nativeInfo`, from `common/jinja/caps.cpp` at the pinned tag, which renders a
  sample with two). `parallel_tool_calls` follows it, so such a model's grammar allows one call per reply.

### Which models get tools

At import, `GgufTemplate.supportsTools` checks whether the template's Jinja code reads a tools
variable. Text that only mentions the word "tools" doesn't count.

Across the 75 templates in llama.cpp's `models/templates` at the pinned tag, it says:

- **Tools** for Qwen 2.5 and 3, Llama 3.1, 3.2 and 3.3, Mistral Nemo and Small, Gemma 4, LFM2.5,
  Granite, Hermes, gpt-oss, GLM, Kimi, DeepSeek V3.2 and V4, and others.
- **Chat only** for Gemma 2, Phi-3.5, SmolLM2 and the DeepSeek R1 distills, whose templates have no
  tools.

`GgufTemplateTest` runs on a sample of them. After the first load, llama.cpp's own detection
(`common_chat_templates_get_caps`, `supports_tool_calls`) can downgrade a model to chat only
(`GgufModels.confirmTools`).

A template that takes tools isn't enough on its own. A model under 1B parameters
(`general.size_label`) is chat only too (`GgufModel.callsTools`, `SmallModels`). Published
benchmarks show models that small rarely use tools well, and on the phone a 0.8B model looped on
refused calls. See docs/design/model-capabilities.md, "Small models and tools".

A chat-only model:

- **Model list**: the on-device provider's model list (`ModelDirectory`) reports `tools = false` for
  it, so the per-chat model sheet shows "Can't use here: no tool calling".
- **Sending**: the send warning offers a model that can use tools, or **Send anyway**. Sent anyway,
  no tools are declared (`GgufWire.request(withTools = false)`) and the model answers in plain text.
- **Fallbacks and helpers**: fallbacks already skip on-device providers. Sub-agents skip models known
  to lack tools (`servesHelper`).
- **Settings**: it shows a "Chat only" pill and an explanation.

### Verified on a computer

The bridge was built for macOS and run through a JNI harness with the same request JSON the app
sends, on two models:

- **Qwen2.5-0.5B-Instruct Q4_K_M** (Apache-2.0):
  - Asked for the weather with a `weather` tool, it returned `weather({"city": "Paris"})` with no
    content, format `peg-native`.
  - Given the tool result, the next step reused 187 of 217 prompt tokens from the KV cache and
    answered "The current weather in Paris is 18°C with light rain."
  - A tool result containing `<|im_end|>` was treated as text.
  - Cancel from another thread stopped decoding after 64 tokens.
  - A prompt larger than the context failed with the `context` kind.
- **SmolLM2-135M-Instruct Q8_0** (Apache-2.0): llama.cpp reported `supports_tool_calls: false`,
  matching the import-time check.
- **A non-GGUF file**: llama.cpp reported "invalid magic characters", which Locus classes as a
  damaged file.

## Prompt caching

The request is a pure function of the transcript. The system prompt is frozen per chat, the tool
list is fixed per chat, and history is append-only (`GgufWireTest`). So step N+1's rendered prompt
starts with step N's prompt plus its reply.

The bridge keeps the tokens in the KV cache (`Session::cached`). It removes only what follows the
longest common prefix (`llama_memory_seq_rm`), so a step prefills only the new tool result or
message. Cache reuse is reported as `cacheRead` in the turn's usage.

Two cases fall back to a full prefill:

- **Sliding-window models** (Gemma, some Mistral): a prefix older than the window is checked, as in
  llama-server.
- **A cancelled prefill.**

### KV cache across reopen (#327)

The KV cache lives in the loaded session, so a chat opened again after the model was unloaded (idle,
another model, a restart) used to read its whole transcript before the first token: tens of seconds
on a long chat. Now each chat's cache is saved to disk after a turn and loaded back on its next turn.

- **Bridge**: `nativeSaveState` writes sequence 0 with `Session::cached` as its tokens
  (`llama_state_seq_save_file`). `nativeLoadState` replaces sequence 0 with a saved state
  (`llama_state_seq_load_file`) and makes its tokens `Session::cached`. A load that fails, or whose
  positions don't match its token count, leaves the cache empty. Both run under the engine lock, like
  generate.
- **Correctness**: generate's prefix check is unchanged. After a load it keeps the tokens that match
  the new prompt and reads only the rest. A state that holds some other transcript can only cost time.
- **Which chat**: `ChatRequest.chatId`, set by the agent loop for the chat's own run (not helpers,
  summaries or one-off prompts). Each loaded session tracks which chat its cache holds
  (`KvOwner`). A turn loads from disk only when the session holds another chat, a helper prompt, or a
  cache an unfinished turn may have cleared.
- **Files** (`GgufKvCache`): `noBackupFilesDir/gguf-kv/`, one state and one sidecar per chat, named
  by a hash of the chat id. The sidecar holds the key and fingerprints of the request's tools and
  messages (`KvPrefix`). The key is the chat, the model file (path, size, modification time), the
  context and batch size, and a format version that names the llama.cpp release. A state is loaded only
  on an exact key match whose tools and system prompt also match, and whose file is the size that was
  written. Any mismatch deletes it.
- **When it's saved**: after a reply that ended on its own or at the output cap, has no tool calls
  (the next step would wait for the save; the step that ends the run is saved), and holds at least
  256 tokens. It runs in the background once the reply is out, and is skipped if another turn ran in
  the meantime. Nothing is saved or loaded while memory is short or the phone is at critical heat,
  and nothing is saved with less than the cap plus 256 MB free.
- **Cap**: 512 MB for all states together. The least recently used (saved or loaded) are deleted
  first, and a state over the cap on its own isn't kept.
- **Invalidation**: a chat's state is deleted when the chat is deleted (with its helpers and temporary
  chats, `ConversationRepository.forgetDeleted`), when a message is edited, and when the chat is
  rewound. A save already under way for a deleted chat is dropped. At start only states of another
  format version, half-written pairs and scratch files are removed. States of a deleted model age out.
- **Fallback**: a missing or damaged file, a key mismatch, a failed load, or a library built without
  these calls all mean the turn reads the transcript in full, as before.

## Memory and thermal limits

### Memory

**At import** (`GgufMemory`):

- The weights are the file, memory-mapped (`LLAMA_LOAD_MODE_MMAP`), but most of them don't stay
  file-backed. At the pinned tag (b12066) ggml-cpu's `ggml_repack_get_optimal_repack_type` copies
  tensors of type Q4_0, Q4_K, Q5_K, Q6_K, Q8_0, IQ4_NL, MXFP4 and Q1_0 into its CPU_REPACK buffer on
  arm64 with NEON and dotprod or i8mm (every phone this matters for); `use_extra_bufts` defaults to
  true and `locus_llama.cpp` leaves it. That buffer is anonymous memory: Android can't drop and re-read
  it, and Google Play's memory vital counts it. On arm64, Q2_K (repacked only on AVX512 and RISC-V),
  Q3_K, Q4_1, Q5_0, Q5_1, the IQ1/IQ2/IQ3 types, IQ4_XS, TQ, F16, BF16 and F32 stay in the file-backed
  mapping, which is not counted by Play's metric. It is still resident memory (Android 17/18's memory
  limits count resident file cache too, #772), so the 65% rule below counts the whole file whatever the
  quantisation. `GgufMemory.repackedShare` turns a file's quantisation into the share counted as anonymous:
  1 for the repacked types and for an unknown one, 0.5 for Q2_K and Q3_K mixes (they hold some Q4_K to
  Q6_K tensors; an estimate, not measured), 0 for the rest.
- The KV cache is `layers × context × kv_heads × (key_length + value_length) × 2` bytes (F16).
- Compute buffers and the runtime are counted as 300 MB plus 5% of the weights.
- The context is the largest of 16K, 8K and 4K that the model was trained for and that keeps the
  total within 65% of the phone's memory. On-device agent chats use a compact system prompt at 16K
  (`PromptBudget`).
- A second budget (#658): from 2027-02-15 Google Play counts an app's anonymous memory (RSS + swap)
  against a limit per RAM tier, 1–2 GB in the background and in a foreground service, where
  screen-off agent and scheduled runs happen (`PlayMemoryLimits`; docs/design/memory-budget.md). The
  anonymous estimate is the repacked weights, the KV cache, the compute overhead and 250 MiB for
  Locus itself (`GgufMemory.anonymousEstimate`; a stand-in until measured). Among the contexts the 65%
  rule allows, the largest whose anonymous estimate is within the phone's background limit is used.
  When none is (the weights alone are over it), the 65% choice stands: a shorter context wouldn't
  make it fit. Phones outside Play's tiers (under 3200 MB or 18 GB and up) keep the 65% choice. The
  import, the file list, the catalogue and a checked download pass the file's quantisation, so they
  agree on the context.

**Before loading**:

- A model whose estimate exceeds the phone's total memory is refused with that sentence ("Too large"
  in Settings): loading it would only get Locus killed.
- Above 65% of memory, or when Android reports low memory, Settings warns and the load goes ahead.
- Over Play's background limit, the model's screen, the file list, the check before a download, the
  Library's download confirmation and the Models picker show a caution note that Android may stop
  screen-off and scheduled runs with it (`BackgroundMemoryWarning`). It never blocks a load, and isn't
  shown for a model that is too large. The load logs it.
- llama.cpp failing to allocate the KV cache or compute buffers maps to a "not enough memory" error.

**When Android kills Locus mid-load** (the low-memory killer can't be caught): a marker file written
around `nativeLoad` survives. On the next start the model shows "Ran out of memory", with what to do
about it. Any load that fails without killing Locus (llama.cpp's init or the model's load, whatever it
throws) clears the marker, puts the status back from "Loading" and reaches the chat as an error.

**The index** (`files/gguf/models.json`, `GgufIndexFile`) is written to a temporary file that is synced
before it replaces the index; the index it replaces is kept as `models.json.bak`, and only an index that
reads becomes the backup. A damaged index (power lost mid-write) reads as the backup, not as "no models",
so the models keep their source, tools finding and crash flag.

### Lifecycle and heat

GGUF models use the same lifecycle as LiteRT-LM (docs/design/battery-thermal.md), because
`OnDeviceEngines` holds either kind, one at a time:

- **Loading**: a model loads on its first message. Loading the other kind unloads it.
- **Idle unload**: `IdleUnloader` unloads after 10 minutes, 2 minutes when hot or in battery saver,
  and 20 seconds when memory is short. Once no Locus screen is visible (`DeviceState.uiHidden`), it
  unloads 60 seconds after the last screen was hidden or the model went idle, whichever is later,
  but never later than it would with a screen visible (`PowerPolicy.idleUnloadAt`). A model that is
  working (a screen-off run) is never unloaded mid-run.
- **Light mode**: 2 threads and at most 512 output tokens. Threads are set per reply
  (`llama_set_n_threads`), so no reload is needed.
- **Critical heat**: llama.cpp's abort flag stops decoding. The reply keeps its text and ends with
  `HeatStop.note`, and any tool call cut off this way isn't run. A reply isn't started when the phone is
  already at critical heat (the chat says why). `generate()` clears the flag as it starts, so a stop
  that lands just before is raised again on the next token. Heat counts only when it is what ended the
  native loop (`GgufHeat`): a reply that finished on its own while the phone crossed critical stays
  finished, tool calls and all.
- **Stop**: the same flag stops decoding. It is checked between tokens and inside `llama_decode`
  through the abort callback, so a long prefill stops too.

The default thread count is half the cores, between 2 and 4. llama.cpp runs at the pace of its
slowest thread, so on big.LITTLE phones the fast cores are the useful ones.

## States

| State | Where it shows |
|---|---|
| Reading the header, copying (with progress and Cancel) | On-device models screen, above the lists |
| Not a GGUF, truncated, unknown version, split into parts, vision projector, unsupported or non-chat architecture, not enough storage | Import banner, with "Pick another file". Nothing is kept |
| Short of memory / too large | Pill and banner in the model's sheet. Too large is refused at load |
| Loading, loaded (CPU, load time, memory, last reply's tok/s), unload | Model sheet and row, from `EngineStatus` |
| Out of memory during load (allocation failure, or Locus killed) | Error in chat, "Ran out of memory" pill and banner |
| Damaged file found at load, unsupported architecture, template failure | Error in chat (`GgufErrors`) |
| Chat only | Pill, sheet text, model picker ("Can't use here: no tool calling"), send warning |
| Context full | `CONTEXT_OVERFLOW`, so the agent compacts and retries. On-device chats never compact at a threshold (a summary on the phone takes minutes); an overflow is summarised (oldest turns dropped until the summary request fits) and the step sent again |
| Deleted while a chat uses it | "This imported model was deleted. Pick another model for this chat." Delete runs under the engine's guard: a step can't load the model between its unload and the file's deletion, and a step that tries meanwhile is told it's being deleted |
| Search: searching, no results, offline, too many requests (429), needs login (gated) | The search screen and a repo's detail, with Try again (and, for gated repos, what to do instead) |
| Checking a file (header), refused (split, projector, not GGUF, private address, http), too large, short on memory, unverified source | The confirm sheet before a download |
| Waiting for Wi-Fi, downloading (speed, time left), paused, checking the SHA-256, failed with Resume or Retry, installed with Use | The download's row and notification |

## Getting models

### Screens

Settings → Models has one **On-device models** row ("2 installed · 3.1 GB"), which the chat's model sheet
reaches through its **Manage models** row. It opens the on-device screens, which are app routes of their own
(`OnDeviceModelsRoute`, `OnDeviceSearchRoute`, `OnDeviceModelRoute`), code in
`feature/settings/…/ondevice/`:

- **On-device models**: a one-line explainer with **Learn more**; **Downloads** pinned at the top
  while any run, with pause, resume and cancel; **Installed**, LiteRT and GGUF models in one list
  with an engine badge, state, size and Tools or Chat only; **Discover**, the LiteRT and GGUF
  catalogues in one list with filter chips (Fits this phone, on by default; Tools; Under 1 GB;
  LiteRT; llama.cpp). With nothing installed, the top three picks that fit come first. The top
  bar has **Search** and **Add** (from a URL, with validation, or a file).
- **Search Hugging Face**: a search field, sort chips and results; a repo opens its detail.
- **Model detail**: name, publisher, licence with a link, parameters, context, tools, and a fit
  verdict for this phone; the files as a selectable list with size and fit, the recommended one
  (Q4_K_M when it fits) pre-selected; Download, then Use in a new chat, Set as default, Unload and
  Delete once installed. A gated repo says why and what to do instead.
  The pick is the catalogue's pinned file when it fits, else Q4_K_M, else the largest quantised file
  that fits (16-bit files, or files whose quantisation the name doesn't say, only when nothing else
  does), else the pinned file when it is only tight, else the smallest, preselected but not marked
  recommended when it is too large to load. The pick ignores Android's `lowMemory` flag
  (`ActivityManager.MemoryInfo.lowMemory`, a moment's state): with it set every file reads as tight,
  which used to move the pick to the smallest file and could flip the preselection while the screen
  was open (#674). The flag still shows the tight warning row and chip. With
  the phone's memory unknown and no Q4_K_M, the middle-sized quantised file is picked. A search
  result's file isn't preselected until its header has been read; tapping the "rough figures" note
  reads it again. A repo holding several model sizes takes the smallest model's shape, so its larger
  models' KV cache is undercounted. A search result's memory
  figures count the KV cache from the header of its smallest file (every quantisation shares the
  model's shape), with a 160 KiB-per-token stand-in until it is read; if it can't be read, a note says
  the figures are rough. Sliding-window models (Gemma 3) are overcounted, the safe direction.

Rows are read by TalkBack as one item ("Qwen3.5 2B, 1.3 GB, fits this phone, supports tools,
Get"), download progress is announced every 10 %, and chips and buttons wrap rather than clip at
large font sizes. Sources were read on 2026-11-03.

### The Hugging Face API

Locus calls four public endpoints on `huggingface.co`, without a token
([Hub API](https://huggingface.co/docs/hub/api), its [OpenAPI description](https://huggingface.co/spaces/huggingface/openapi),
and `huggingface_hub`'s [`HfApi` reference](https://huggingface.co/docs/huggingface_hub/package_reference/hf_api),
checked against live answers recorded in `core/ondevice/src/test/resources/hf/`):

| Call | Used for |
|---|---|
| `GET /api/models?search=…&filter=gguf&sort=downloads\|trendingScore&direction=-1&limit=30&expand[]=downloads&expand[]=likes&expand[]=gated&expand[]=cardData&expand[]=lastModified` | Search. `filter=gguf` keeps repos with GGUF files; `cardData.license` is the licence |
| `GET /api/models/{repo}?expand[]=cardData&expand[]=gated&expand[]=sha` | A repo's licence, whether it's gated (`false`, `"auto"` or `"manual"`), and the commit `main` is at |
| `GET /api/models/{repo}/revision/{rev}` | The commit a branch, tag or `refs/pr/N` is at (`sha`) |
| `GET /api/models/{repo}/tree/{commit}?recursive=true` | Every file with `size`; Git LFS files also have `lfs.oid`, the **SHA-256** of the content, and `lfs.size` |

Files download from `https://huggingface.co/{repo}/resolve/{commit}/{path}`, which answers `302` to
a signed CDN URL (`us.aws.cdn.hf.co`, Xet storage) that honours `Range` with `206` and a
`Content-Range`. A gated repo's files answer `401` with `X-Error-Code: GatedRepo`
([gated models](https://huggingface.co/docs/hub/models-gated)). Too many requests answer `429` with
`RateLimit: "api";r=0;t=<seconds>` (`api` bucket: 500 requests per 5 minutes for anonymous callers
at the time of writing; [rate limits](https://huggingface.co/docs/hub/rate-limits)), which Locus shows
as "Try again in …".

### How each source is verified

| Source | Pinned to | Checked against | Label |
|---|---|---|---|
| Recommended | The commit, file, size and SHA-256 in `catalog.json` | That SHA-256 | Verified |
| Search | The commit `main` is at when the repo is opened | `lfs.oid` from the tree at that commit | Verified |
| URL on huggingface.co (`…/resolve/…` or `…/blob/…`, also `hf.co`) | The link's revision, resolved to a commit when checked | `lfs.oid` at that commit | Verified |
| Any other https URL | The URL | Nothing published: its SHA-256 is computed and shown | **Unverified source**, with a confirm step |

Before any download, Locus reads the file's header (its first few megabytes) from the pinned URL and
runs the import's checks: not a GGUF, unsupported or non-chat architecture, a split part or a vision
projector are refused before the download starts. The header also gives what the confirm step shows:
tool calling, parameters, quantisation and the memory estimate for this phone (`GgufMemory`), with
the same "too large" refusal and "short on memory" warning as an imported model. After the download
the SHA-256 is computed and compared (a mismatch deletes the file), the header is checked again
(`GgufModels.adopt`), and the file moves into `files/gguf/` with one rename. The model's sheet shows
where it came from and its SHA-256.

Search lists a repo's `.gguf` files with size and quantisation. Split parts (`-00001-of-00003`) are
listed but can't be picked: the import refuses them, and loading splits would need
`llama_model_load_from_splits` and every part downloaded, which is left for later. `mmproj` files are
labelled "Vision projector", `mtp-…` files "Draft head" and importance matrices "Not a model".

### Downloads

`GgufDownloads` runs each download as a WorkManager job in the foreground, with the LiteRT-LM
downloads' "Model downloads" notification channel, so it carries on in the background. Where Android refuses
the foreground (the job starts again while Locus isn't open, #888), it goes on as an ordinary job, which Android may
stop after some minutes and WorkManager starts again. It:

- checks free storage before starting and while writing (200 MB is left free); when the server ignores
  `Range` and sends the whole file again, the old `.part` file's space counts as free, since it is
  written over;
- shows progress, speed and time left in Settings and the notification;
- pauses (the job is cancelled, the `.part` file kept), resumes with `Range: bytes=N-` (a `200` starts
  over; a `206` at another offset is never spliced in), and cancels (the `.part` file is deleted);
- keeps a finished file of unknown size whose resume gets `416` with `Content-Range: bytes */N` equal
  to the file's length (Locus was stopped while checking it), and goes straight to the check; a body
  that ends before the length the server announced is a broken download, resumed, never installed;
- shows "Checking" from the moment the last byte is on disk, and stops the SHA-256 pass as soon as the
  download is paused (nothing is installed after a pause);
- waits for an unmetered network unless Settings → Battery & heat allows mobile data, with "Use
  mobile data" on a waiting download, as for LiteRT-LM;
- writes `files/gguf-downloads/<id>.part` opened with `O_NOFOLLOW`, and a new one with `O_CREAT|O_EXCL`
  (`NOFOLLOW_LINKS`, `CREATE_NEW`), so nothing is written through a link at that name;
- survives Locus being stopped: unfinished downloads are kept in `downloads.json` and show as paused,
  or carry on if WorkManager still holds their job.
- always ends in a state the row shows: every failure, Errors included (a class that failed to
  initialise), becomes "Download failed" with the reason (paths and URLs scrubbed) and Retry or
  Remove, and a job that ends while the row still says it's working (watched through WorkManager)
  does too. Nothing waits on a spinner forever;
- never keeps the same file twice: a file already installed (same SHA-256) is reported as "Already
  on this phone", a second download of a file already downloading carries that one on, and
  `GgufModels.adopt` builds the model record before it moves the file, so a failure can't leave an
  unrecorded `.gguf` behind. At start, such a file left by an earlier build is recorded (a pending
  verified download of it vouches for it) and a byte-for-byte `-2` copy is deleted.

**Retries.** A lost connection, a timeout, a `408`, `429` or `5xx` doesn't fail the row: the job
returns `Result.retry()` and WorkManager tries again with its exponential backoff (from 30 s), the row
showing the download queued, up to `DownloadRetry.MAX_ATTEMPTS` (5) failures in a row. They're
counted in a `<id>.failures` file (`TransientFailures`), not by WorkManager's `runAttemptCount`, which
also counts the times Android stopped the job (Wi-Fi lost); a success, a final failure or the user
starting the download again resets the count. What trying again can't
fix fails at once with its reason: a `404`/`410`, a gated repo, another `4xx`, too little storage, a
file that isn't a usable GGUF. When storage runs out on the way, what was downloaded stays and the row
offers Resume. A checksum mismatch deletes the file and offers Retry, but doesn't
download gigabytes again by itself. Cancelling the job (Pause) closes the connection, which OkHttp
reports as an I/O error; `ModelHttp` checks for cancellation first, so a pause stays a pause and
never turns into "Download failed", and an error the transfer reports while the job is being
cancelled (the body ending early, say) leaves the row paused too (`GgufInstallTest`). A disk that
fills while the last bytes are flushed is a permanent failure, not a retry.

### LiteRT-LM downloads

The two LiteRT-LM models (`OnDeviceModels`, `ModelDownloadWorker`) download the same way as GGUF
files: `LiteRtDownload` runs `GgufTransfer` through `ModelHttp` and `PublicModelNetwork`, so they
get the same Range resume (a `200` starts over, a `206` at another offset is never spliced in), the
same storage, size and SHA-256 checks against the catalogue, the same network rules and the same
retries. Before, they used `HttpURLConnection` directly: every failure, a server error included,
ended the job as a success with "Download failed", and a cancel during a read could be recorded as a
failure.

- **Promotion.** The checked `.part` moves over `<id>.litertlm` (atomic rename), then the
  `<id>.verified` marker is written (through a temporary file) with the SHA-256. A move that fails
  is a failure, not "Ready", and keeps the checked `.part`, so Retry only checks and moves it.
- **The marker.** A model is installed only when its file has the catalogue's size and the marker
  holds the catalogue's SHA-256. An old, empty or unreadable marker, or a file that went missing or
  changed size, shows the model as not downloaded (with Download) instead of failing in the engine
  at load; `isReady` checks again before every load. The file isn't re-hashed at start: the
  download hashed it before it wrote the marker. Tested in `LiteRtDownloadTest` and
  `GgufInstallTest`.
- If Android refuses the foreground start, the row fails with that reason instead of waiting forever,
  and so does any unexpected error during the download (a bad redirect address, a `SecurityException`),
  instead of leaving the row on "Downloading".
- The row says "Waiting" only while no bytes arrive: before the job starts, between retries, and
  after Android stopped it. "Waiting for Wi-Fi" is for a job that needs an unmetered network (its
  work data says so, so a retry after Locus restarted still shows it); while bytes arrive the row
  shows speed and time left. After a restart, a job WorkManager still holds shows as waiting.
- When Android stops a job (Wi-Fi lost, the network switched), WorkManager keeps it and carries it
  on by itself, so the row (and a GGUF row too) waits again from the partial file; only Pause,
  Cancel or Delete, recorded in memory before the cancel (`stopped`), shows it paused.

No Room schema changed: downloads and the new model fields (`source`, `sha256`, `verified`) are in the
GGUF JSON index files.

### Network rules

Every request goes through `PublicModelNetwork` (core/data), which is fetch_url's network with no
allowed local hosts: the app's OkHttp client with `FetchDns` (each DNS answer is checked at connect
time, so a name that rebinds to `192.168.x.x`, `10.x`, `127.0.0.1`, link-local or `fc00::/7` fails),
no proxy, and redirects followed by `ModelHttp` one hop at a time. Each hop must be https, carry no
user name or password, and pass `FetchGuard.refusal`. So a pasted URL, or a redirect from one, can't
reach the phone's LAN, a router, or a server running in Locus's Linux. Plain `http://` is refused, and
so is a redirect from https to http. Requests carry only `User-Agent: Locus (on-device model download)`
and `Range`: no token, cookie or anything about the user, and nothing reaches the model.

**No Hugging Face token in v1.** Gated repos (Meta's and Google's own uploads, for example) are
labelled "Needs login" in search and refused with that reason. Ungated re-uploads exist for most of
them. A token would mean a new secret in the vault, a sign-in screen and a rule that it's only ever
sent to huggingface.co (not to the CDN it redirects to); left for a follow-up.

### The recommended list

`core/ondevice/src/main/resources/dev/locus/core/ondevice/gguf/catalog.json`, written and checked by
`tools/gguf-catalog.py` (`--update` re-pins every entry to its repo's current `main`; without it, it
verifies and exits 1 on any difference). For each entry it reads the size and SHA-256 from the tree,
refuses gated repos, and reads the file's GGUF header with a Range request for the architecture,
trained context, KV cache size and whether the template declares tools (the same rule as
`GgufTemplate.supportsTools`). `GgufCatalogTest` checks every entry has a commit, size and SHA-256,
runs on the pinned llama.cpp, is a single-file model and calls tools.
Every week `tools/pinned_downloads.py` checks each pinned file against the Hub's own SHA-256 and size,
and notes when the repo's `main` now serves a different file ([CI](ci.md#pinned-downloads)).

The criteria: small instruct models from their makers or the main GGUF publishers (unsloth,
ggml-org), ungated, Q4_K_M (llama.cpp's usual size and quality balance), whose template declares
tools, from 0.5 to 2.7 GB so there's one for a 4 GB phone and one for a 12 GB one.

| Entry | Repo (publisher) | File | Size | Licence | Why |
|---|---|---|---|---|---|
| Qwen3.5 0.8B | unsloth/Qwen3.5-0.8B-GGUF | Q4_K_M | 0.53 GB | Apache-2.0 | Fastest; any phone. Chat only: under 1B parameters (its template takes tools, but BFCL-V4 25.3, TAU2 11.6) |
| LFM2.5 1.2B Instruct | LiquidAI/LFM2.5-1.2B-Instruct-GGUF (maker) | Q4_K_M | 0.73 GB | LFM Open License 1.0 (free below $10M yearly revenue; not OSI) | Built for phones: fast prefill, tools |
| Qwen3.5 2B | unsloth/Qwen3.5-2B-GGUF | Q4_K_M | 1.28 GB | Apache-2.0 | The default pick: tools, long context |
| SmolLM3 3B | ggml-org/SmolLM3-3B-GGUF (llama.cpp's org) | Q4_K_M | 1.92 GB | Apache-2.0 | Fully open data and recipe; tools |
| Llama 3.2 3B Instruct | unsloth/Llama-3.2-3B-Instruct-GGUF | Q4_K_M | 2.02 GB | Llama 3.2 Community License | Meta's repo is gated; this copy isn't |
| Granite 4.0 Micro | ibm-granite/granite-4.0-micro-GGUF (maker) | Q4_K_M | 2.10 GB | Apache-2.0 | Tuned for tool calling and instructions |
| Qwen3.5 4B | unsloth/Qwen3.5-4B-GGUF | Q4_K_M | 2.74 GB | Apache-2.0 | Strongest that fits an 8 GB phone |

Considered and left out:

- **Phi-4-mini-instruct** (MIT): the GGUF's template takes tools only from a `tools` field on the
  system message (`message['tools']`), never from the `tools` variable llama.cpp renders with, so
  Locus marks it chat only.
- **Gemma 3 1B/4B**: its template has no tools (chat only). **Gemma 4 E2B/E4B** GGUFs exist
  (ggml-org, Apache-2.0), but Locus already offers Gemma 4 through LiteRT-LM, which can use the GPU.
- **SmolLM2**: chat only (no tools in its template). **Qwen2.5** and **Qwen3**: superseded by Qwen3.5
  at the same sizes.
- **Meta's and Google's own repos**: gated.
- **LFM3 1.7B**: published the day this was written; its revision was still moving.

## Not done

- GPU offload: deferred; [GPU offload](#gpu-offload) has the evidence and what would reopen it.
- KleidiAI.
- Images (`mtmd` and an mmproj file).
- Thinking: `enable_thinking` is off. Models that always think still stream their reasoning.
- A benchmark for GGUF models (the LiteRT-LM benchmark is unchanged).
- A Hugging Face token for gated repos ([Getting models](#getting-models)).
- Split models (`-00001-of-0000N`): refused, as for imports.
- A chat that already has messages and is switched to a GGUF model with a smaller context keeps the
  system prompt it was created with (it's the cached prefix). Overflow compaction handles it. A chat
  with nothing sent yet gets its prompt built again for the new model's window, and a new chat's prompt
  is sized for the model it starts on (`ChatWindowRule`), not the provider's saved window, which is its
  default model's.
