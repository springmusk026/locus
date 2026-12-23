package dev.locus.core.ondevice

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.workDataOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import dev.locus.core.ondevice.gguf.DownloadException
import dev.locus.core.ondevice.gguf.TransferRate
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** A model that runs on the phone. Files come from the LiteRT community on Hugging Face (Apache-2.0). */
data class OnDeviceModel(
    val id: String,
    val name: String,
    val description: String,
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
    /**
     * The total phone memory (GB) this model is meant for. Below it Locus warns before download and
     * load but doesn't block. See [OnDeviceCatalog] for the sources.
     */
    val minRamGb: Int,
    /** Its parameters as its name gives them ("E2B": 2B effective), for [callsTools]. */
    val sizeLabel: String? = null,
) {
    /** Whether Locus gives it tools: LiteRT-LM's Gemma models take tools unless too small ([dev.locus.core.model.SmallModels]). */
    val callsTools: Boolean get() = dev.locus.core.model.SmallModels.callsTools(true, sizeLabel)
}

/**
 * The models Locus offers. Minimum RAM follows Google AI Edge Gallery's allowlist for the same
 * LiteRT-LM files (model_allowlists/1_0_22.json: Gemma-4-E2B-it 8 GB, Gemma-4-E4B-it 12 GB). The
 * model cards' S26 Ultra figures (2K context) agree in shape: E2B uses about 0.7 GB of CPU memory on
 * GPU and 1.7 GB on CPU; E4B 0.7 GB on GPU and 3.3 GB on CPU, on top of what Android and other apps
 * hold. Locus asks for a 16K context, which needs more KV cache than those benchmarks.
 *
 * Download URLs name a commit, never a branch, because the size and SHA-256 are fixed.
 */
object OnDeviceCatalog {
    val models = listOf(
        OnDeviceModel(
            id = "gemma-4-e2b",
            name = "Gemma 4 E2B",
            description = "Fast, good for everyday tasks. Best on phones with 8 GB of memory or more.",
            url = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/0cf3bf1bda4b23e529296ca85ea8ba97807e027c/gemma-4-E2B-it.litertlm",
            sizeBytes = 2_588_147_712,
            sha256 = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
            minRamGb = 8,
            sizeLabel = "E2B",
        ),
        OnDeviceModel(
            id = "gemma-4-e4b",
            name = "Gemma 4 E4B",
            description = "Smarter but slower. Best on phones with 12 GB of memory or more.",
            url = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/f254b5ba6e36f7d89cc7892e268e9877bc20f0a0/gemma-4-E4B-it.litertlm",
            sizeBytes = 3_659_530_240,
            sha256 = "0b2a8980ce155fd97673d8e820b4d29d9c7d99b8fa6806f425d969b145bd52e0",
            minRamGb = 12,
            sizeLabel = "E4B",
        ),
    )
}

sealed interface ModelState {
    data object NotDownloaded : ModelState
    /**
     * [waiting]: no bytes are arriving; the job waits for its network or its next try. [wifiOnly]: it
     * waits for an unmetered one, so it's only set together with [waiting]. While bytes arrive,
     * [bytesPerSecond] and [etaSeconds] say how fast, once they're known.
     */
    data class Downloading(
        val bytes: Long,
        val total: Long,
        val wifiOnly: Boolean = false,
        val waiting: Boolean = wifiOnly,
        val bytesPerSecond: Long? = null,
        val etaSeconds: Long? = null,
    ) : ModelState
    data object Verifying : ModelState
    data object Ready : ModelState
    data class Failed(val message: String) : ModelState
}

@Singleton
class OnDeviceModels @Inject constructor(
    @param:ApplicationContext private val context: Context,
    network: dev.locus.core.ondevice.gguf.ModelNetwork,
    private val jobs: ModelJobs = ModelJobs(context),
) {

    val catalog = OnDeviceCatalog.models

    private val dir = File(context.filesDir, "models").apply { mkdirs() }
    private val failures = TransientFailures(dir)
    private val files = LiteRtDownload(dev.locus.core.ondevice.gguf.GgufTransfer(dev.locus.core.ondevice.gguf.ModelHttp(network)), dir)

    private val _states = MutableStateFlow(catalog.associate { it.id to initialState(it) })
    val states: StateFlow<Map<String, ModelState>> = _states.asStateFlow()

    /** Ids the user paused, cancelled or deleted since they last started them: a cancelled run of one stays stopped. */
    private val stopped: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    init {
        // After a restart, a job WorkManager still holds carries on by itself: show it waiting, not stopped.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            catalog.forEach { m ->
                if (_states.value[m.id] != ModelState.NotDownloaded) return@forEach
                val job = jobs.pending(workName(m.id)) ?: return@forEach
                _states.update { s ->
                    if (s[m.id] == ModelState.NotDownloaded && m.id !in stopped) s + (m.id to waiting(m, job.unmeteredOnly)) else s
                }
            }
        }
    }

    fun model(id: String): OnDeviceModel? = catalog.firstOrNull { it.id == id }

    fun file(model: OnDeviceModel) = files.file(model)

    /**
     * Whether [id] can be loaded: it finished downloading and its file and marker still match the
     * catalogue. A file or marker that went away or changed turns it back into "not downloaded", so a
     * load says so instead of failing in the engine.
     */
    fun isReady(id: String): Boolean {
        if (_states.value[id] != ModelState.Ready) return false
        val ok = model(id)?.let(files::installed) == true
        if (!ok) set(id, ModelState.NotDownloaded)
        return ok
    }

    /** Bytes of a paused or interrupted download that [download] would resume from; 0 when there are none. */
    fun partialBytes(id: String): Long = File(dir, "$id.part").takeIf { it.exists() }?.length() ?: 0

    /** The phone's memory now: total, advertised (API 34+), available and Android's low-memory flag. */
    fun deviceMemory(): DeviceMemory = runCatching {
        val info = android.app.ActivityManager.MemoryInfo()
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        am?.getMemoryInfo(info) ?: return@runCatching unknownMemory()
        val advertised = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) info.advertisedMem else null
        DeviceMemory(info.totalMem, advertised, info.availMem, info.lowMemory)
    }.getOrDefault(unknownMemory()) // Unknown (0) never gates a model; also where there is no ActivityManager (JVM tests).

    /** Whether [id] fits this phone's memory; null for an unknown model. */
    fun ramCheck(id: String): RamCheck? = model(id)?.let { MemoryGate.check(it.minRamGb, deviceMemory()) }

    private fun unknownMemory() = DeviceMemory(0, null, 0, false)

    private fun initialState(model: OnDeviceModel): ModelState = if (files.installed(model)) ModelState.Ready else ModelState.NotDownloaded

    /**
     * Starts or resumes a download as a WorkManager job with a progress notification, so it keeps
     * going when the user leaves the app. Partial files resume with an HTTP Range request.
     */
    fun download(id: String, unmeteredOnly: Boolean = true) = enqueue(id, unmeteredOnly, ExistingWorkPolicy.KEEP)

    /**
     * A download waiting for Wi-Fi, started now over any network: the user chose to spend mobile data.
     * The partial file is kept, so it resumes where it was.
     */
    fun downloadOverAnyNetwork(id: String) = enqueue(id, unmeteredOnly = false, ExistingWorkPolicy.REPLACE)

    private fun enqueue(id: String, unmeteredOnly: Boolean, policy: ExistingWorkPolicy) {
        val model = model(id) ?: return
        if (isReady(id)) return
        stopped.remove(id)
        set(id, waiting(model, unmeteredOnly))
        failures.reset(id) // the user started it: a full set of automatic retries again
        jobs.enqueue(
            workName(id),
            OneTimeWorkRequestBuilder<ModelDownloadWorker>()
                .setInputData(workDataOf(ModelDownloadWorker.KEY_MODEL to id, ModelDownloadWorker.KEY_WIFI_ONLY to unmeteredOnly))
                // Gigabytes: by default only on an unmetered network (Settings → Battery & heat).
                .setConstraints(Constraints.Builder().setRequiredNetworkType(downloadNetwork(unmeteredOnly)).build())
                .build(),
            policy,
        )
    }

    /** [model]'s row while its job waits for a network ([wifiOnly]: an unmetered one) or its next try. */
    private fun waiting(model: OnDeviceModel, wifiOnly: Boolean) =
        ModelState.Downloading(partialBytes(model.id), model.sizeBytes, wifiOnly = wifiOnly, waiting = true)

    /**
     * The row after [model]'s run was cancelled. Stopped by the user: not downloaded (the partial file
     * stays for Resume). Stopped by Android (Wi-Fi lost, the network switched): WorkManager still
     * holds the job and carries it on by itself, so it's waiting again.
     */
    private fun afterStop(model: OnDeviceModel) {
        val waiting = jobs.pending(workName(model.id))?.let { waiting(model, it.unmeteredOnly) }
        // [stopped] is read as the row is written, so a Pause during the read above isn't written over.
        _states.update { s -> s + (model.id to if (waiting != null && model.id !in stopped) waiting else ModelState.NotDownloaded) }
    }

    /**
     * Called by [ModelDownloadWorker]: the transfer, the check against the catalogue and the move into
     * place. A lost connection or a server error asks to be tried again later, while [DownloadRetry]
     * allows; anything else ends in [ModelState.Failed] with the reason, never a row left on
     * "Downloading". A cancel is rethrown, never turned into a failure, even when it reached the
     * download as an error ([afterStop] says what the row shows then). [wifiOnly] is the job's own
     * network rule (its work data), for the row while it waits for the next try.
     */
    suspend fun runDownload(id: String, wifiOnly: Boolean, onProgress: suspend (Long, Long) -> Unit): DownloadOutcome {
        val model = model(id) ?: return DownloadOutcome.Failed
        val rate = TransferRate()
        // Running now, so the row stops saying it waits while the connection opens.
        set(id, ModelState.Downloading(partialBytes(id), model.sizeBytes))
        val failure = try {
            files.run(model, onVerifying = { set(id, ModelState.Verifying) }) { bytes, _ ->
                val r = rate.sample(System.nanoTime(), bytes, model.sizeBytes)
                set(id, ModelState.Downloading(bytes, model.sizeBytes, bytesPerSecond = r.bytesPerSecond, etaSeconds = r.etaSeconds))
                onProgress(bytes, model.sizeBytes)
            }
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            afterStop(model)
            throw e
        } catch (e: DownloadException) {
            e
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            // Anything else (a bad redirect address, an Error): the row says what broke instead of spinning.
            DownloadException("Locus couldn't finish this download: ${dev.locus.core.ondevice.gguf.GgufErrorText.scrub(e)}", autoRetry = false, cause = e)
        }
        if (failure != null && !currentCoroutineContext().isActive) {
            afterStop(model)
            currentCoroutineContext().ensureActive()
        }
        return settle(model, failure, wifiOnly)
    }

    /** The row and the job's outcome after a run that ended in [failure] (null: it worked). */
    private fun settle(model: OnDeviceModel, failure: DownloadException?, wifiOnly: Boolean): DownloadOutcome = when {
        failure == null -> {
            failures.reset(model.id)
            set(model.id, ModelState.Ready)
            DownloadOutcome.Done
        }
        failure.autoRetry && DownloadRetry.retryLater(failure, failures.record(model.id)) -> {
            set(model.id, waiting(model, wifiOnly))
            DownloadOutcome.RetryLater
        }
        else -> {
            failures.reset(model.id)
            set(model.id, ModelState.Failed(failure.message ?: failure.toString()))
            DownloadOutcome.Failed
        }
    }

    /** Called by [ModelDownloadWorker] when the job failed outside [runDownload] (Android refused the foreground start). */
    internal fun failed(id: String, message: String) = set(id, ModelState.Failed(message))

    fun cancel(id: String) {
        stopped.add(id) // before the cancel, so the run it stops sees it was the user
        jobs.cancel(workName(id))
        set(id, ModelState.NotDownloaded)
    }

    private fun workName(id: String) = "model-download-$id"

    fun delete(id: String) {
        cancel(id)
        val model = model(id) ?: return
        files.marker(model).delete()
        file(model).delete()
        files.part(model).delete()
        failures.reset(id)
        set(id, ModelState.NotDownloaded)
    }

    private fun set(id: String, state: ModelState) = _states.update { it + (id to state) }
}

/** The network a model download needs: unmetered (Wi-Fi) by default, any connection when the user allows mobile data. */
fun downloadNetwork(unmeteredOnly: Boolean): NetworkType = if (unmeteredOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
