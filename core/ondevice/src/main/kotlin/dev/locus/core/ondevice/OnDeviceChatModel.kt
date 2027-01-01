package dev.locus.core.ondevice

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.benchmark
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.ToolCall
import com.google.ai.edge.litertlm.tool
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.ModelRun
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import com.google.ai.edge.litertlm.Conversation
import dev.locus.core.llm.DeviceConditions
import dev.locus.core.model.PowerPolicy
import dev.locus.core.model.isGgufModel
import dev.locus.core.ondevice.gguf.GgufChatModel
import dev.locus.core.ondevice.gguf.GgufKvTurns
import dev.locus.core.ondevice.gguf.KvKey
import dev.locus.core.ondevice.gguf.KvOwner
import dev.locus.core.ondevice.gguf.KvPrefix
import dev.locus.core.ondevice.gguf.KvTurn
import dev.locus.core.ondevice.gguf.KvTurnEnd
import dev.locus.core.ondevice.gguf.NativeLlamaState
import dev.locus.core.ondevice.gguf.GgufModel
import dev.locus.core.ondevice.gguf.GgufModels
import dev.locus.core.ondevice.gguf.GgufWire
import dev.locus.core.ondevice.gguf.LlamaNative
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps one on-device model loaded (loading takes seconds and gigabytes) and hands out chat models
 * that use it: a LiteRT-LM engine for the catalogue's models, or llama.cpp for an imported GGUF file
 * (docs/design/llamacpp.md). Only one model of either kind is loaded at a time, and both follow the
 * same lifecycle: loaded on first use, unloaded when idle ([IdleUnloader]), light mode and the stop
 * at critical heat.
 *
 * Every LiteRT-LM call (initialize, createConversation, sendMessageAsync, close) runs on [dispatcher],
 * one dedicated background thread, so engine work never lands on the main thread or ties up the
 * shared IO pool, and native calls are serialised.
 */
@Singleton
class OnDeviceEngines @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val models: OnDeviceModels,
    /** Heat, battery saver and memory: idle unloading, light mode and the stop at critical heat. */
    val conditions: DeviceConditions,
    private val gguf: GgufModels,
    /**
     * Marks every LiteRT-LM native step (load, reply, close) so a native crash there is noticed at the next
     * start, and turns GPU off for a model whose GPU took Locus down (docs/design/ondevice-crash-guard.md).
     */
    val crashGuard: NativeCrashGuard,
    /** Reads attached photos for a request; the app's reads the workspace through the workspace, never through a link (#597). */
    internal val attachments: dev.locus.core.llm.AttachmentReader,
    /** llama.cpp KV caches saved per chat, so a reopened GGUF chat doesn't read its whole transcript again. */
    private val kvCache: OnDeviceKvCache = OnDeviceKvCache(context),
) {
    private val lock = Mutex()
    private var loaded: LoadedEngine? = null

    /** Models being deleted: not loaded again meanwhile (#588). */
    private val deleting = DeletingModels()

    /** [threads] is the CPU thread count asked for (null: LiteRT-LM's default); unused on GPU. */
    private class LoadedEngine(val modelId: String, val engine: Engine, val backend: Accelerator, val threads: Int?)

    /** A GGUF model loaded in llama.cpp: [handle] is the native session (locus_llama.cpp). */
    /** [parallelCalls]: whether its template can show a reply with several calls ([GgufWire.Info.supportsParallelToolCalls]). */
    private class LoadedLlama(val modelId: String, val handle: Long, val parallelCalls: Boolean = true) {
        /** Which chat its KV cache holds ([GgufKvTurns]). */
        val kv = KvOwner()
    }

    private val kvTurns = GgufKvTurns(kvCache::storeOrNull, NativeLlamaState)

    private var llama: LoadedLlama? = null

    /**
     * llama.cpp's CPU threads: half the cores, 2 to 4. Phones pair a few fast cores with slower ones, and
     * llama.cpp runs at the pace of its slowest thread, so using every core is slower than using the fast
     * ones. Light mode uses [LIGHT_CPU_THREADS]; the count is set per reply, so a change needs no reload.
     */
    internal val llamaThreads: Int = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

    private val _lightMode = MutableStateFlow(false)

    /**
     * Light mode, chosen by the user from the warning before an on-device reply while the phone is hot
     * or in battery saver: replies are capped at [LIGHT_MAX_OUTPUT_TOKENS] and a CPU engine runs on
     * [LIGHT_CPU_THREADS] threads. It ends by itself once the phone is cool and out of battery saver.
     * GPU stays GPU: its prefill is several times faster than CPU's, and no published source shows CPU
     * using less energy per token (docs/design/battery-thermal.md).
     */
    val lightMode: StateFlow<Boolean> = _lightMode.asStateFlow()

    fun setLightMode(on: Boolean) {
        _lightMode.value = on
    }

    private val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    internal val dispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "locus-litert").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    private val tracker = EngineStatusTracker()

    /** Which reply has shown nothing since its model was loaded; its chat says so and offers Stop. */
    val firstToken = FirstTokenWatch(background)

    /** Ends a reply at Stop also when its native call hangs. */
    internal val stoppable = StoppableReplies(background, tracker.status.map { it.loading }, onLeft = firstToken::over)

    /** The agent runs still going that used the loaded model ([ModelRun]): it isn't idle meanwhile ([IdleUnloader]). */
    private val runHolds = RunHolds()

    /**
     * "Try GPU again" for [modelId]: GPU is first again at its next load. A copy of it loaded on CPU is
     * unloaded so that load comes on the next use, unless it is replying (then it stays until idle).
     */
    suspend fun retryGpu(modelId: String) {
        withContext(Dispatchers.IO) { crashGuard.retryGpu(modelId) }
        val s = status.value
        if (s.modelId == modelId && s.backend == Accelerator.CPU) unload()
    }

    /** Which model is loaded, on which backend (only as actually created), and how fast it ran. */
    val status: StateFlow<EngineStatus> = tracker.status

    /** Speeds of recent replies by their trimmed text, for the line under an on-device reply. Memory only. */
    val recentTurns: StateFlow<Map<String, TurnSpeed>> = tracker.recentTurns

    /**
     * The conversation left over from the last finished turn, kept so the next agent step only has to
     * prefill the new message instead of the whole transcript. Only touched while [lock] is held.
     */
    internal var live: LiveConversation? = null

    init {
        // An idle model holds gigabytes: unload it after a while, sooner in battery saver, when hot or when memory is short.
        // Not while an agent run that used it is still going (a long tool call, an approval), unless memory is short.
        IdleUnloader(
            background,
            idle = status.map { it.loaded && !it.busy && !it.benchmarking },
            conditions = conditions.state,
            inUse = runHolds.holding(status.map { it.modelId }),
            unload = ::unload,
        )
        // Light mode ends once the phone is back to normal.
        background.launch {
            conditions.state.collect { s -> if (!s.hot && !s.powerSave && _lightMode.value) _lightMode.value = false }
        }
    }

    fun chatModel(modelId: String): ChatModel =
        if (isGgufModel(modelId)) GgufChatModel(this, modelId) else OnDeviceChatModel(this, modelId)

    /** Whether [modelId]'s loaded template takes several calls in one reply; true until it's loaded and said otherwise. */
    internal fun llamaParallelCalls(modelId: String): Boolean = llama?.takeIf { it.modelId == modelId }?.parallelCalls ?: true

    internal fun ggufSendsTools(modelId: String): Boolean = gguf.model(modelId)?.callsTools == true

    /**
     * Runs [block] with the GGUF model [modelId] loaded in llama.cpp, loading it first if needed. Called within an agent
     * run ([ModelRun]), the run holds the model until it ends ([RunHolds]); so does [withEngine].
     */
    internal suspend fun <T> withLlama(modelId: String, chatId: String?, block: suspend (GgufModel, Long) -> T): T = lock.withLock {
        val model = gguf.model(modelId) ?: throw OnDeviceRefusals.importedModelDeleted()
        val load = suspend { (llama?.takeIf { it.modelId == modelId } ?: loadLlama(model)).also { holdForRun(modelId) } }
        tracker.reply(firstToken, chatId?.let { ServedReply(it, modelId) }, load) { current ->
            // A load can find the template takes no tools (GgufModels.confirmTools): this turn already
            // goes out chat only, as the picker and "What was sent" now say.
            block(gguf.model(modelId) ?: model, current.handle)
        }
    }

    private suspend fun holdForRun(modelId: String) {
        currentCoroutineContext()[ModelRun]?.let { runHolds.hold(it.job, modelId) }
    }

    /**
     * Before a GGUF turn, with [lock] held: restores the chat's saved KV cache when the session holds another's
     * (docs/design/llamacpp.md, "KV cache across reopen"). Null when [handle] isn't the loaded session.
     */
    internal fun kvBegin(model: GgufModel, handle: Long, request: ChatRequest, withTools: Boolean): KvTurn? {
        val owner = llama?.takeIf { it.handle == handle }?.kv ?: return null
        return runCatching { kvBeginFor(owner, model, handle, request, withTools) }
            .onFailure { android.util.Log.w(TAG, "KV cache restore failed", it) }.getOrNull()
    }

    private fun kvBeginFor(owner: KvOwner, model: GgufModel, handle: Long, request: ChatRequest, withTools: Boolean): KvTurn {
        val key = request.chatId?.let { id ->
            val file = gguf.file(model)
            KvKey(id, file.absolutePath, file.length(), file.lastModified(), model.contextTokens, LLAMA_BATCH)
        }
        val prefix = if (key == null) emptyList() else KvPrefix.of(request, withTools)
        return kvTurns.begin(owner, handle, key, prefix, GgufKvTurns.backOff(conditions.state.value))
    }

    /**
     * After a finished GGUF turn: saves its KV cache when it's worth it, in the background once the reply is out.
     * The save takes [lock], so it never overlaps a generate, and is dropped if the model was unloaded meanwhile.
     */
    internal fun kvEnd(turn: KvTurn?, end: KvTurnEnd) {
        if (turn == null || !kvTurns.end(turn, end, GgufKvTurns.backOff(conditions.state.value))) return
        background.launch(Dispatchers.IO) {
            lock.withLock {
                // Memory or heat may have turned while the reply finished or another turn held the lock.
                if (llama?.kv !== turn.owner || GgufKvTurns.backOff(conditions.state.value)) return@withLock
                runCatching { kvTurns.save(turn, end.cachedTokens) }.onFailure { android.util.Log.w(TAG, "KV cache save failed", it) }
            }
        }
    }

    private fun loadLlama(model: GgufModel): LoadedLlama {
        if (!gguf.isReady(model.id)) throw LlmException("${model.name}'s file is missing. Delete it in Settings → Models and network and import it again.")
        // A model bigger than the phone's memory would only get Locus killed mid-load.
        if (gguf.tooLarge(model)) throw gguf.tooLargeError(model)
        closeLoaded()
        gguf.ramWarning(model)?.let { android.util.Log.w(TAG, "loading ${model.id}: $it") }
        // Over Play's background memory limit: noted, never refused (#658).
        gguf.backgroundWarning(model)?.let { android.util.Log.w(TAG, "loading ${model.id}: ${it.english()}") }
        tracker.loading(model.id)
        // After loading() is shown, so a delete that read the status before it can't miss this load (#588).
        deleting.refuseLoad(model.id) { tracker.unloaded() }
        // Every failure settles the status and comes back as an LlmException (#588): init throws LlamaNativeException too.
        val systemInfo = LlamaLoad.step(onFailed = { tracker.loadFailed(model.id, it) }, mapError = LlamaLoad::initError) {
            LlamaNative.init(context.applicationInfo.nativeLibraryDir)
        }
        val memoryBefore = processMemoryBytes()
        val started = System.nanoTime()
        gguf.loadStarted(model.id)
        val handle = try {
            LlamaLoad.step(onFailed = { tracker.loadFailed(model.id, it) }, mapError = { e -> LlamaLoad.loadError(model, e) }) {
                LlamaNative.nativeLoad(gguf.file(model).path, model.contextTokens, llamaThreads, LLAMA_BATCH)
            }
        } catch (e: Exception) {
            // Any failure Locus survives clears the marker, so the next start doesn't flag a crash. An Error (out of
            // memory) leaves it, as a killed process does: the model then shows "Ran out of memory".
            gguf.loadFinished(model.id, ok = false)
            throw e
        }
        gguf.loadFinished(model.id, ok = true)
        val info = runCatching { GgufWire.info(String(LlamaNative.nativeInfo(handle), Charsets.UTF_8)) }.getOrNull()
        gguf.confirmTools(model.id, info?.supportsToolCalls)
        val millis = (System.nanoTime() - started) / 1_000_000
        val memory = processMemoryBytes()?.let { after -> memoryBefore?.let { after - it } }
        android.util.Log.i(TAG, "loaded ${model.id} (${info?.description}) ctx=${info?.contextTokens} tools=${info?.supportsToolCalls} in $millis ms; $systemInfo")
        tracker.loaded(model.id, LoadedBackend(Unit, Accelerator.CPU, gpuFailure = null), millis, memory)
        return LoadedLlama(model.id, handle, parallelCalls = info?.supportsParallelToolCalls != false).also { llama = it }
    }

    internal suspend fun <T> withEngine(modelId: String, chatId: String?, block: suspend (Engine, Accelerator) -> T): T = lock.withLock {
        val threads = if (_lightMode.value) LIGHT_CPU_THREADS else null
        // A CPU engine is created with its thread count, so a change of light mode means loading it again.
        val load = suspend {
            (loaded?.takeIf { it.modelId == modelId && (it.backend == Accelerator.GPU || it.threads == threads) } ?: load(modelId, threads))
                .also { holdForRun(modelId) }
        }
        tracker.reply(firstToken, chatId?.let { ServedReply(it, modelId) }, load) { current -> block(current.engine, current.backend) }
    }

    internal fun recordTurn(reply: String, speed: TurnSpeed) = tracker.turn(reply, speed)

    private fun load(modelId: String, threads: Int?): LoadedEngine {
        val model = models.model(modelId) ?: throw LlmException("Unknown on-device model $modelId.")
        if (!models.isReady(modelId)) throw LlmException("${model.name} isn't downloaded yet. Download it in Settings → Models and network.")
        closeLoaded()
        val ramWarning = models.ramCheck(modelId)?.let { MemoryGate.warning(model.name, it) }
        if (ramWarning != null) android.util.Log.w(TAG, "loading $modelId: $ramWarning")
        tracker.loading(modelId)
        deleting.refuseLoad(modelId) { tracker.unloaded() }
        val path = models.file(model).path
        val memoryBefore = processMemoryBytes()
        val started = System.nanoTime()
        crashGuard.recover()
        // GPU is much faster where the driver supports it; fall back to CPU otherwise, or go straight to CPU
        // when GPU took Locus down before. The backend reported is the one the engine was created with.
        val result = try {
            BackendLoader.load(skipGpu = crashGuard.isGpuOff(modelId)) { accelerator ->
                crashGuard.during(modelId, accelerator, NativePhase.LOAD) { createEngine(path, accelerator, threads) }
            }
        } catch (e: Throwable) {
            tracker.loadFailed(modelId, BackendLoader.reason(e, 200))
            if (e !is Exception) throw e
            throw LlmException("Couldn't load ${model.name}: ${e.message}" + (ramWarning?.let { " $it" } ?: ""), cause = e)
        }
        val millis = (System.nanoTime() - started) / 1_000_000
        val memory = processMemoryBytes()?.let { after -> memoryBefore?.let { after - it } }
        android.util.Log.i(
            TAG,
            "loaded $modelId on ${result.backend} in $millis ms, ≈${memory?.div(1_000_000)} MB" +
                (result.gpuFailure?.let { " (GPU failed: $it)" } ?: "") + " (thread ${Thread.currentThread().name})",
        )
        tracker.loaded(modelId, result, millis, memory)
        return LoadedEngine(modelId, result.engine, result.backend, threads).also { loaded = it }
    }

    /** A fully initialised engine on [accelerator], or an exception with nothing left allocated. */
    private fun createEngine(path: String, accelerator: Accelerator, threads: Int?): Engine {
        refuseGpuIfForcedOff(accelerator)
        // The vision encoder is loaded on demand, so declaring it costs nothing until a photo is sent.
        val config = EngineConfig(
            modelPath = path,
            backend = backendFor(accelerator, threads),
            visionBackend = backendFor(accelerator, threads),
            maxNumTokens = MAX_TOKENS,
            cacheDir = context.cacheDir.path,
        )
        val engine = Engine(config)
        try {
            engine.initialize()
        } catch (e: Throwable) {
            runCatching { engine.close() }
            throw e
        }
        // The label comes from what the engine holds, so it can't say GPU for a CPU engine.
        check((engine.engineConfig.backend is Backend.GPU) == (accelerator == Accelerator.GPU)) { "Engine backend doesn't match the request." }
        return engine
    }

    private fun closeLoaded() {
        val engine = loaded
        if (engine != null) {
            // Closing can die in native code too (seen with the GPU delegate): marked like a load.
            crashGuard.during(engine.modelId, engine.backend, NativePhase.CLOSE) {
                live?.conversation?.closeQuietly()
                runCatching { engine.engine.close() }
            }
        } else {
            live?.conversation?.closeQuietly()
        }
        live = null
        loaded = null
        llama?.let { LlamaNative.nativeFree(it.handle) }
        llama = null
    }

    /**
     * Deletes [modelId] with [delete], unloading it first, and no agent step can load it again in between (#588):
     * a file deleted while mapped keeps its space until the process ends. False while it's replying.
     */
    suspend fun deleteModel(modelId: String, delete: () -> Unit): Boolean = deleting.during(modelId) {
        if (status.value.modelId == modelId && !unload()) false else true.also { delete() }
    }

    /**
     * Frees the loaded engine. Returns false, leaving it loaded, while a reply is being generated; an
     * agent run that is between steps simply loads it again for its next step. Explicit unloads (Settings, a delete,
     * Try GPU again) don't wait for the runs holding it ([RunHolds]): only [IdleUnloader] does.
     */
    suspend fun unload(): Boolean {
        // Asked before the engine's thread is, which a reply that hangs may be blocking.
        if (!lock.tryLock()) return false
        try {
            withContext(dispatcher) {
                closeLoaded()
                tracker.unloaded()
            }
            return true
        } finally {
            lock.unlock()
        }
    }

    /**
     * Runs LiteRT-LM's own benchmark on [modelId] with a fixed short prompt: [BENCH_PREFILL] prefill and
     * [BENCH_DECODE] decode tokens, GPU first and CPU if that fails. The chat engine is unloaded first
     * so two copies never share the memory. The result stays in memory on the phone.
     */
    suspend fun runBenchmark(modelId: String): BenchmarkResult {
        // Said before the engine's thread is asked, which a reply that hangs may be blocking.
        if (lock.isLocked) throw busyReplying()
        return benchmarkNow(modelId)
    }

    private fun busyReplying() = LlmException("A reply is being generated on this phone. Try again when it finishes.")

    @OptIn(ExperimentalApi::class)
    private suspend fun benchmarkNow(modelId: String): BenchmarkResult = withContext(dispatcher) {
        val model = models.model(modelId) ?: throw LlmException("Unknown on-device model $modelId.")
        if (!models.isReady(modelId)) throw LlmException("${model.name} isn't downloaded yet.")
        if (!lock.tryLock()) throw busyReplying()
        tracker.benchmarkStarted()
        try {
            closeLoaded()
            tracker.unloaded()
            val path = models.file(model).path
            crashGuard.recover()
            val run = BackendLoader.load(skipGpu = crashGuard.isGpuOff(modelId)) { accelerator ->
                refuseGpuIfForcedOff(accelerator)
                // A benchmark loads, generates and closes in one native call: marked as a load.
                crashGuard.during(modelId, accelerator, NativePhase.LOAD) {
                    benchmark(
                        path, backendFor(accelerator), null, null, BENCH_PREFILL, BENCH_DECODE,
                        context.cacheDir.path, Contents.of(BENCH_PROMPT), null, null, MAX_TOKENS,
                    )
                }
            }
            val info = run.engine
            BenchmarkResult(
                modelId = modelId,
                backend = run.backend,
                gpuFailure = run.gpuFailure,
                loadSeconds = info.initTimeInSecond,
                prefillTokens = info.lastPrefillTokenCount,
                prefillPerSecond = info.lastPrefillTokensPerSecond,
                decodeTokens = info.lastDecodeTokenCount,
                decodePerSecond = info.lastDecodeTokensPerSecond,
            ).also {
                android.util.Log.i(TAG, "benchmark $modelId: $it")
                tracker.benchmarkDone(it)
            }
        } catch (e: Exception) {
            tracker.benchmarkFailed(BackendLoader.reason(e, 200))
            throw e
        } finally {
            lock.unlock()
        }
    }

    /**
     * Testing hook for the CPU fallback path, debuggable builds only: with a file named [FORCE_CPU_FILE]
     * in the app's files directory, GPU creation fails as a real GPU failure would. Create it with
     * `adb shell run-as <package> touch files/force-cpu`.
     */
    private fun refuseGpuIfForcedOff(accelerator: Accelerator) {
        if (accelerator != Accelerator.GPU) return
        val debuggable = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (debuggable && java.io.File(context.filesDir, FORCE_CPU_FILE).exists()) {
            throw IllegalStateException("GPU turned off for testing ($FORCE_CPU_FILE)")
        }
    }

    /** This process's proportional memory, including graphics memory Android attributes to it. */
    private fun processMemoryBytes(): Long? = runCatching {
        val info = android.os.Debug.MemoryInfo()
        android.os.Debug.getMemoryInfo(info)
        info.totalPss * 1024L
    }.getOrNull()?.takeIf { it > 0 }

    private companion object {
        const val TAG = "LocusOnDevice"
        const val MAX_TOKENS = ON_DEVICE_CONTEXT_TOKENS
        const val FORCE_CPU_FILE = "force-cpu"
        /** llama.cpp's prompt batch: its default, a fair trade between prefill speed and compute-buffer memory. */
        const val LLAMA_BATCH = 512
        const val BENCH_PREFILL = 256
        const val BENCH_DECODE = 128
        const val BENCH_PROMPT = "Explain in three short sentences why the sky is blue."

        fun backendFor(accelerator: Accelerator, threads: Int? = null): Backend = when (accelerator) {
            Accelerator.GPU -> Backend.GPU()
            Accelerator.CPU -> Backend.CPU(threadCount = threads)
        }
    }
}

/** Light mode's CPU threads: fewer cores busy draws less power at once, so the phone heats more slowly. */
const val LIGHT_CPU_THREADS = 2

/** Light mode's cap on a reply's length, in tokens: less decoding is less work, on any backend. */
const val LIGHT_MAX_OUTPUT_TOKENS = 512

/**
 * How an on-device reply ended: [cutOff] when it stopped before the model ended it (heat, an output cap), which a
 * summary is checked for (core/agent `Compaction.summaryProblem`).
 */
internal fun onDeviceStopReason(hasCalls: Boolean, cutOff: Boolean): StopReason = when {
    hasCalls -> StopReason.TOOL_USE
    cutOff -> StopReason.MAX_TOKENS
    else -> StopReason.END_TURN
}

/** Whether a reply that decoded [decoded] tokens used all of its [cap] (null: no cap, or the runtime didn't say). */
internal fun reachedOutputCap(decoded: Int?, cap: Int?): Boolean = decoded != null && cap != null && decoded >= cap

/** The on-device engine's context window; new chats on it get a system prompt sized for it. */
const val ON_DEVICE_CONTEXT_TOKENS = 16_384

/** A LiteRT-LM conversation that has seen exactly [consumed] under the system prompt and tools in [key]. */
internal class LiveConversation(val conversation: Conversation, val key: String, val consumed: List<TurnKey>)

internal fun Conversation.closeQuietly() {
    if (isAlive) runCatching { close() }
}

/**
 * Adapts LiteRT-LM to the agent's [ChatModel]. LiteRT-LM conversations are stateful, but the agent
 * sends the whole transcript every step. When the previous step's conversation has seen all but the
 * newest message it is reused (see [OnDeviceEngines.live]); otherwise a conversation is rebuilt from
 * the history (all but the last message) and the last message is sent. Tools are declared from their JSON
 * schemas; automatic tool calling is off so the agent loop runs tools and approvals itself.
 */
internal class OnDeviceChatModel(private val engines: OnDeviceEngines, private val modelId: String) : ChatModel {

    override val format = ApiFormat.ON_DEVICE

    override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
        // Turns with nothing in them (a reply that was only reasoning, #494) are left out, as every adapter does.
        val messages = dev.locus.core.llm.EmptyContent.sendable(request.messages)
        engines.withEngine(modelId, request.chatId) { engine, backend ->
            // The whole turn is one native step for the crash guard: building the conversation, decoding, closing it.
            engines.crashGuard.during(modelId, backend, NativePhase.GENERATE) {
                // Photos go to the model only with the newest user message; older ones are referenced by path.
                val lastUser = messages.indexOfLast { it.role == Role.USER }
                val tools = OnDeviceText.tools(request)
                val light = engines.lightMode.value
                val key = configKey(request.system, tools) + if (light) "\u0000light" else ""
                val turns = messages.map(TurnKey::of)

                // Reuse the conversation from the previous step when it has seen exactly this transcript
                // except the newest message: only that message is prefilled, the rest is already in its
                // KV cache. Anything else (an edit, a retry, another chat, other tools) rebuilds it.
                val cached = engines.live
                engines.live = null
                val reuse = cached?.takeIf { it.key == key && it.conversation.isAlive && TranscriptPrefix.continues(it.consumed, turns) }
                if (cached != null && reuse == null) cached.conversation.closeQuietly()

                val conversation: Conversation
                val last: com.google.ai.edge.litertlm.Message
                if (reuse != null) {
                    conversation = reuse.conversation
                    last = toLiteRt(messages.last(), withImages = messages.lastIndex == lastUser).single()
                } else {
                    val history = messages.flatMapIndexed { i, m -> toLiteRt(m, withImages = i == lastUser) }
                    last = history.lastOrNull() ?: throw LlmException("Nothing to send.")
                    val config = ConversationConfig(
                        systemInstruction = Contents.of(request.system),
                        initialMessages = history.dropLast(1),
                        tools = tools.map { spec -> tool(SchemaTool(spec.name, spec.description, spec.inputSchema)) },
                        automaticToolCalling = false,
                        maxOutputToken = if (light) LIGHT_MAX_OUTPUT_TOKENS else null,
                    )
                    conversation = engine.createConversation(config)
                }

                var keep = false
                try {
                    // Tokens already in the KV cache, so this turn's prefill can be estimated afterwards.
                    val kvBefore = runCatching { conversation.getTokenCount() }.getOrNull()
                    val started = System.nanoTime()
                    var firstTokenMs = -1L
                    var pieces = 0
                    val text = StringBuilder()
                    val calls = mutableListOf<Part.ToolCall>()
                    // Ids made up for this reply: `call_<random>_<n>`, never the same in two replies or two chats (#521).
                    val idPrefix = dev.locus.core.llm.CallIds.replyPrefix()
                    val channels = linkedMapOf<String, StringBuilder>()
                    // Calls recovered from a LiteRT parse error (see GemmaCallRepair); the turn then ends there.
                    var repaired: List<GemmaCallRepair.Call> = emptyList()
                    // Set when the phone reached critical heat mid-reply and decoding was stopped (see below).
                    val stoppedHot = AtomicBoolean(false)
                    callbackFlow {
                        val finished = AtomicBoolean(false)
                        // At critical heat, stop decoding now and keep what was written (PowerPolicy.stopLocalGeneration).
                        val heatWatch = launch {
                            engines.conditions.state.first(PowerPolicy::stopLocalGeneration)
                            if (!finished.get()) {
                                stoppedHot.set(true)
                                runCatching { conversation.cancelProcess() }
                                // Don't wait on the runtime's callback to end the stream: what was written so far is the reply.
                                finished.set(true)
                                close()
                            }
                        }
                        conversation.sendMessageAsync(last, object : MessageCallback {
                            override fun onMessage(message: com.google.ai.edge.litertlm.Message) {
                                trySend(message)
                            }

                            override fun onDone() {
                                finished.set(true)
                                close()
                            }

                            override fun onError(throwable: Throwable) {
                                finished.set(true)
                                // The cancel above ends the stream with an error; that is a clean stop, not a failure.
                                if (stoppedHot.get()) {
                                    close()
                                    return
                                }
                                val recovered = GemmaCallRepair.fromError(throwable.message)
                                if (recovered.isNotEmpty()) {
                                    repaired = recovered
                                    close()
                                } else {
                                    close(LlmException("On-device model error: ${throwable.message}", cause = throwable))
                                }
                            }
                        })
                        // Cancelled mid-reply (user pressed stop): stop decoding instead of letting it run on.
                        awaitClose { heatWatch.cancel(); if (!finished.get()) runCatching { conversation.cancelProcess() } }
                    }.buffer(Channel.UNLIMITED).collect { message ->
                        if (firstTokenMs < 0) {
                            firstTokenMs = (System.nanoTime() - started) / 1_000_000
                            engines.firstToken.over()
                        }
                        pieces++
                        val delta = message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                        if (delta.isNotEmpty()) {
                            text.append(delta)
                            emit(ChatEvent.TextDelta(delta))
                        }
                        message.channels.forEach { (name, value) -> channels.getOrPut(name) { StringBuilder() }.append(value) }
                        message.toolCalls.forEach { call ->
                            val id = "$idPrefix${calls.size + 1}"
                            calls += Part.ToolCall(id, call.name, toJson(call.arguments).toString())
                            emit(ChatEvent.ToolCallStarted(id, call.name))
                        }
                    }
                    val repairedIds = mutableSetOf<String>()
                    repaired.forEach { call ->
                        val id = "$idPrefix${calls.size + 1}"
                        repairedIds += id
                        calls += Part.ToolCall(id, call.name, call.arguments.toString())
                        emit(ChatEvent.ToolCallStarted(id, call.name))
                    }
                    if (repaired.isNotEmpty()) android.util.Log.w(TAG, "repaired ${repaired.size} malformed tool call(s): ${repaired.map { it.name }}")
                    val totalMs = (System.nanoTime() - started) / 1_000_000
                    val kvAfter = runCatching { conversation.getTokenCount() }.getOrNull()
                    val speed = runtimeSpeed(conversation, backend)
                        ?: SpeedMath.estimate(backend, pieces, firstTokenMs, totalMs, kvBefore, kvAfter)
                    android.util.Log.i(
                        TAG,
                        "turn done: backend=$backend reused=${reuse != null} history=${messages.size} firstToken=${firstTokenMs}ms " +
                            "total=${totalMs}ms kvTokens=$kvBefore→$kvAfter pieces=$pieces speed=$speed " +
                            "text=${text.length} calls=${calls.size} channels=${channels.mapValues { it.value.length }}",
                    )
                    if (stoppedHot.get()) {
                        // A cut-off tool call isn't run; the note says why the reply ends here, and stays in the chat.
                        val note = HeatStop.note(droppedCalls = calls.size + repaired.size)
                        calls.clear()
                        repairedIds.clear()
                        repaired = emptyList()
                        text.append(note)
                        emit(ChatEvent.TextDelta(note))
                        android.util.Log.w(TAG, "stopped at critical thermal status after ${text.length} chars")
                    } else if (text.isBlank() && calls.isEmpty()) {
                        // Some model builds route the answer to a named channel; use it unless it's reasoning.
                        val reasoning = listOf("thought", "think", "analysis", "reason")
                        val answer = channels.filterKeys { name -> reasoning.none { name.contains(it, true) } }.values.joinToString("") { it }.trim()
                        if (answer.isEmpty()) throw LlmException("The on-device model returned an empty reply. Try again, or rephrase.", retryable = true)
                        text.append(answer)
                        emit(ChatEvent.TextDelta(answer))
                    }
                    val reply = text.toString()
                    engines.recordTurn(reply, speed)
                    // Keep the conversation for the next step: the agent will send this transcript plus our
                    // reply (as it builds it from the turn) plus one new message.
                    // After a repaired call LiteRT's own state is unreliable; start fresh next step.
                    // After a stop for heat LiteRT's state is unreliable too (a cancel isn't rolled back).
                    if (repaired.isEmpty() && !stoppedHot.get()) {
                        engines.live = LiveConversation(conversation, key, turns + TurnKey.assistant(reply, calls))
                        keep = true
                    }
                    emit(
                        ChatEvent.Completed(
                            AssistantTurn(
                                text = reply,
                                toolCalls = calls,
                                // LiteRT-LM's onDone() doesn't say why decoding ended; a reply stopped for heat, or one
                                // that used light mode's whole output cap, was cut off (a summary must not pass as whole).
                                stopReason = onDeviceStopReason(
                                    hasCalls = calls.isNotEmpty(),
                                    cutOff = stoppedHot.get() || reachedOutputCap(speed.decodeTokens, if (light) LIGHT_MAX_OUTPUT_TOKENS else null),
                                ),
                                format = ApiFormat.ON_DEVICE,
                                rawPayload = null,
                                repairedCallIds = repairedIds,
                            ),
                        ),
                    )
                } finally {
                    // An error, cancellation or empty reply leaves the conversation in an unknown state.
                    if (!keep) conversation.closeQuietly()
                }
            }
        }
    }.flowOn(engines.dispatcher).let(engines.stoppable::of)

    /**
     * LiteRT-LM's own token counts and rates for the turn, when the runtime records them (it may only
     * do so with its experimental benchmark mode on, which Locus leaves off for chats). Null otherwise.
     */
    @OptIn(ExperimentalApi::class)
    private fun runtimeSpeed(conversation: Conversation, backend: Accelerator): TurnSpeed? = runCatching {
        val info = conversation.getBenchmarkInfo()
        SpeedMath.fromRuntime(backend, info.lastPrefillTokenCount, info.lastPrefillTokensPerSecond, info.lastDecodeTokenCount, info.lastDecodeTokensPerSecond)
    }.getOrNull()

    /** Everything besides the messages that shapes the conversation; a change means it must be rebuilt. */
    private fun configKey(system: String, tools: List<dev.locus.core.model.ToolSpec>): String =
        buildString {
            append(system)
            tools.forEach { append('\u0000').append(it.name).append('\u0000').append(it.description).append('\u0000').append(it.inputSchema) }
        }

    private fun toLiteRt(message: Message, withImages: Boolean): List<com.google.ai.edge.litertlm.Message> = when (message.role) {
        Role.USER -> {
            // The photos' bytes, read through the checked reader: LiteRT-LM never opens a workspace path itself (#597).
            val (images, others) = OnDeviceText.readImages(message, withImages, engines.attachments)
            val note = OnDeviceText.userNote(message, images.map { it.first }, others)
            listOf(
                if (images.isEmpty()) com.google.ai.edge.litertlm.Message.user(note)
                else com.google.ai.edge.litertlm.Message.user(Contents.of(images.map { Content.ImageBytes(it.second) } + Content.Text(note))),
            )
        }
        Role.ASSISTANT -> listOf(
            com.google.ai.edge.litertlm.Message.model(
                Contents.of(message.text),
                message.toolCalls.map { ToolCall(it.name, fromJson(it.argumentsJson)) },
                emptyMap(),
            ),
        )
        Role.TOOL -> listOf(
            com.google.ai.edge.litertlm.Message.tool(
                Contents.of(message.toolResults.map { Content.ToolResponse(it.toolName, OnDeviceText.toolText(it)) }),
            ),
        )
    }

    private companion object {
        const val TAG = "LocusOnDevice"

    }

    /** Declares a tool to the model by its JSON schema; never executed here (automatic calling is off). */
    private class SchemaTool(private val name: String, private val description: String, private val schema: JsonObject) : OpenApiTool {
        override fun getToolDescriptionJsonString(): String =
            JsonObject(mapOf("name" to JsonPrimitive(name), "description" to JsonPrimitive(description), "parameters" to schema)).toString()

        override fun execute(paramsJsonString: String): String = "{\"error\":\"not executed on device\"}"
    }

    private fun toJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is String -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to toJson(v) })
        is Iterable<*> -> JsonArray(value.map(::toJson))
        else -> JsonPrimitive(value.toString())
    }

    private fun fromJson(json: String): Map<String, Any?> {
        val obj = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(json) as JsonObject }.getOrNull() ?: return emptyMap()
        return obj.mapValues { (_, v) -> plain(v) }
    }

    private fun plain(e: JsonElement): Any? = when (e) {
        is JsonNull -> null
        is JsonPrimitive -> if (e.isString) e.content else e.booleanOrNull ?: e.longOrNull ?: e.doubleOrNull ?: e.content
        is JsonObject -> e.mapValues { plain(it.value) }
        is JsonArray -> e.map(::plain)
    }
}
