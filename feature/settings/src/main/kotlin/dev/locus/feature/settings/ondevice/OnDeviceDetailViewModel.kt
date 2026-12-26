package dev.locus.feature.settings.ondevice

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.designsystem.UiText
import dev.locus.core.ondevice.DeviceMemory
import dev.locus.core.ondevice.EngineStatus
import dev.locus.core.ondevice.GpuOff
import dev.locus.core.ondevice.MemoryGate
import dev.locus.core.ondevice.ModelState
import dev.locus.core.ondevice.OnDeviceCatalog
import dev.locus.core.ondevice.gguf.BackgroundMemoryWarning
import dev.locus.core.ondevice.gguf.GgufCatalog
import dev.locus.core.ondevice.gguf.GgufCatalogEntry
import dev.locus.core.ondevice.gguf.GgufDownload
import dev.locus.core.ondevice.gguf.GgufDownloadState
import dev.locus.core.ondevice.gguf.GgufMemory
import dev.locus.core.ondevice.gguf.GgufModel
import dev.locus.core.ondevice.gguf.GgufShape
import dev.locus.core.ondevice.gguf.GgufSources
import dev.locus.core.ondevice.gguf.HfFile
import dev.locus.core.ondevice.gguf.HfFileKind
import dev.locus.core.ondevice.gguf.HfFileRef
import dev.locus.core.ondevice.gguf.HfRepoInfo
import dev.locus.feature.settings.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** One downloadable file of a model: a quantisation, with its size and how it fits this phone. */
data class QuantOption(
    val path: String,
    val fileName: String,
    /** The file's quantisation ("Q4_K_M"), when it has one. */
    val quant: String?,
    val sizeBytes: Long,
    val ramBytes: Long?,
    /** The verdict shown, with Android's live low-memory flag: the warning row and the chip. */
    val fit: Fit,
    val sha256: String?,
    /** Why it can't be downloaded (split, projector, draft head), or null. */
    val problem: UiText?,
    /** The recommended pick, pre-selected. */
    val recommended: Boolean = false,
    /** What the file is when it has no [quant]: a split part, a vision projector, a draft head. */
    val kind: UiText? = null,
    /**
     * The verdict without Android's momentary low-memory flag ([steadyMemory]): what [OnDeviceDetailViewModel.recommend]
     * picks by, so a moment of memory pressure doesn't move the pick to the smallest file (#674).
     */
    val steadyFit: Fit = fit,
    /** Over Google Play's background memory limit on this phone ([GgufMemory.backgroundWarning]); a note, never a block. */
    val background: BackgroundMemoryWarning? = null,
) {
    val usable: Boolean get() = problem == null
}

/** What the detail screen shows about the model, before or after it's installed. */
data class ModelInfo(
    val name: String,
    /** A Hub owner or a publisher's name, or our "Imported file". */
    val publisher: UiText,
    val description: String?,
    val engine: Engine,
    val license: String?,
    val licenseUrl: String?,
    val params: String?,
    val contextTokens: Int?,
    val tools: Boolean?,
    /** Where it's pinned: "unsloth/Qwen3.5-2B-GGUF at f6d5376". */
    val source: UiText?,
)

/** A model on the phone, as the detail screen shows it. */
data class InstalledInfo(
    val modelId: String,
    val sizeBytes: Long,
    val ramBytes: Long?,
    val architecture: String?,
    val quant: String?,
    val contextTokens: Int?,
    val trainedContext: Int?,
    val sha256: String?,
    val verified: Boolean,
    val source: String?,
    val loadCrashed: Boolean,
    val hasTemplate: Boolean,
    /** Over Google Play's background memory limit on this phone at its context ([GgufModel.backgroundWarning]). */
    val background: BackgroundMemoryWarning? = null,
)

data class DetailUiState(
    val loading: Boolean = true,
    /** The model couldn't be looked up (offline, gated, not found). */
    val problem: Problem? = null,
    val info: ModelInfo? = null,
    val options: List<QuantOption> = emptyList(),
    /** More files are being listed from the Hub (a catalogue entry's other quantisations). */
    val optionsLoading: Boolean = false,
    val optionsProblem: Problem? = null,
    /** The model's header is being read, so the files' memory figures use a fallback for now. */
    val estimateLoading: Boolean = false,
    /** The header couldn't be read: the memory figures use a fallback KV cache size and are rough. */
    val estimateRough: Boolean = false,
    val selected: String? = null,
    val download: ActiveDownload? = null,
    val installed: InstalledInfo? = null,
    val engine: EngineStatus = EngineStatus(),
    val isDefault: Boolean = false,
    /** GPU is off for this model after it took Locus down there; "Try GPU again" clears it. LiteRT-LM models only. */
    val gpuOff: GpuOff? = null,
    val check: OfferCheck = OfferCheck.Idle,
    val memory: DeviceMemory = DeviceMemory(0, null, 0, false),
    /** A message after an action ("Deleted", "Couldn't unload while replying"). */
    val notice: UiText? = null,
    /** The model was deleted: the screen goes back. */
    val gone: Boolean = false,
) {
    val selectedOption: QuantOption? get() = options.firstOrNull { it.path == selected }
    /** The verdict for this phone: the selected file's, or the installed model's. */
    val fit: Fit get() = installed?.ramBytes?.let { ggufFit(it, memory) } ?: selectedOption?.fit ?: Fit.Unknown

    /** The installed model's or the selected file's note that it goes over Play's background memory limit; none when too large. */
    val background: BackgroundMemoryWarning? get() = backgroundNote(fit, if (installed != null) installed.background else selectedOption?.background)
}

/** The detail of one model, from a catalogue, a search result or the phone ([ModelKey]). */
@HiltViewModel
class OnDeviceDetailViewModel @Inject constructor(private val actions: OnDeviceActions) : ViewModel() {
    private val key = MutableStateFlow<ModelKey?>(null)
    private val remote = MutableStateFlow(Remote())
    private val selected = MutableStateFlow<String?>(null)
    private val check = MutableStateFlow<OfferCheck>(OfferCheck.Idle)
    private val extra = MutableStateFlow(Extra())
    private var loadJob: Job? = null
    private var checkJob: Job? = null

    /** What came from the Hub for this key. */
    private data class Remote(
        val loading: Boolean = false,
        val problem: Problem? = null,
        val repo: HfRepoInfo? = null,
        val files: List<HfFile>? = null,
        val filesLoading: Boolean = false,
        val filesProblem: Problem? = null,
        /** A search result's shape (KV cache per token, trained context), read from one of its files. */
        val shape: GgufShape? = null,
        val shapeLoading: Boolean = false,
        val shapeFailed: Boolean = false,
    )

    private data class Extra(val defaultModel: String? = null, val notice: UiText? = null, val gone: Boolean = false)

    private val local = combine(actions.liteRt.states, actions.engines.status, actions.gguf.models, actions.downloads.downloads, actions.engines.crashGuard.gpuOff) { s, e, g, d, off -> Local(s, e, g, d, off) }

    private data class Local(
        val states: Map<String, ModelState>,
        val engine: EngineStatus,
        val gguf: List<GgufModel>,
        val downloads: List<GgufDownload>,
        val gpuOff: Map<String, GpuOff>,
    )

    val uiState: StateFlow<DetailUiState> = combine(key, remote, local, combine(selected, check, extra, ::Triple)) { k, r, l, (sel, c, x) ->
        if (k == null) return@combine DetailUiState()
        val memory = actions.liteRt.deviceMemory()
        val d = detail(k, r, l, sel, memory)
        d.copy(
            check = c, isDefault = d.installed != null && d.installed.modelId == x.defaultModel, notice = x.notice, gone = d.gone || x.gone,
            engine = l.engine, memory = memory, gpuOff = d.installed?.let { l.gpuOff[it.modelId] }.takeIf { k is ModelKey.LiteRt },
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DetailUiState())

    /** Shows [value]; called once per screen with its route's key. */
    fun load(value: ModelKey) {
        if (key.value == value) return
        key.value = value
        selected.value = null
        remote.value = Remote()
        refreshDefault()
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            when (value) {
                is ModelKey.Repo -> loadRepo(value.repo)
                is ModelKey.Catalog -> {
                    val entry = GgufCatalog.models.firstOrNull { it.id == value.id } ?: return@launch
                    remote.value = Remote(filesLoading = true)
                    remote.value = try {
                        Remote(files = actions.downloads.sources.tree(entry.repo, entry.revision))
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Remote(filesProblem = Problem.of(e))
                    }
                }
                else -> Unit
            }
        }
    }

    /**
     * A search result: its files, then the header of the smallest usable one. Every quantisation of a model shares
     * its shape, and the KV cache is a large part of what a file needs, so the memory figures wait for it.
     * A header that can't be read leaves the fallback KV size and a note, not an error.
     */
    private suspend fun loadRepo(repo: String) {
        remote.value = Remote(loading = true)
        val loaded = try {
            val (info, files) = actions.downloads.sources.files(repo)
            if (info.gated) Remote(problem = Problem.of(dev.locus.core.ondevice.gguf.HfError.Gated(repo)), repo = info) else Remote(repo = info, files = files)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Remote(problem = Problem.of(e))
        }
        val probe = loaded.files?.filter { it.usable }?.minByOrNull { it.sizeBytes }
        if (probe == null) {
            remote.value = loaded
            return
        }
        remote.value = loaded.copy(shapeLoading = true)
        val ref = HfFileRef(repo, loaded.repo?.sha ?: "main", probe.path)
        remote.value = try {
            loaded.copy(shape = actions.downloads.sources.shape(ref))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            loaded.copy(shapeFailed = true)
        }
    }

    /** Tries the Hub again after a failure. */
    fun retry() {
        val k = key.value ?: return
        key.value = null
        load(k)
    }

    fun select(path: String) {
        selected.value = path
    }

    // The default is read first and then merged in: copying extra.value before the suspending read wrote back a
    // stale snapshot, undoing a notice (Deleted, Unloaded) set while it was being read.
    private fun refreshDefault() = viewModelScope.launch {
        val defaultModel = actions.defaultModel.first()
        extra.update { it.copy(defaultModel = defaultModel) }
    }

    private fun installedId(): String? = uiState.value.installed?.modelId

    /** Downloads the selected file: a catalogue file directly, anything else after its header is checked. */
    fun download() = viewModelScope.launch {
        val state = uiState.value
        when (val k = key.value) {
            is ModelKey.LiteRt -> actions.get(k)
            is ModelKey.Catalog -> {
                val entry = GgufCatalog.models.firstOrNull { it.id == k.id } ?: return@launch
                val option = state.selectedOption
                if (option == null || option.path == entry.file) actions.get(k) else checkFile(HfFileRef(entry.repo, entry.revision, option.path))
            }
            is ModelKey.Repo -> {
                val repo = remote.value.repo ?: return@launch
                val option = state.selectedOption ?: return@launch
                checkFile(HfFileRef(repo.id, repo.sha ?: return@launch, option.path))
            }
            else -> Unit
        }
    }

    private fun checkFile(ref: HfFileRef) {
        checkJob?.cancel()
        check.value = OfferCheck.Checking(ref.fileName)
        checkJob = viewModelScope.launch {
            check.value = try {
                OfferCheck.ready(actions.downloads.sources.offer(ref, actions.liteRt.deviceMemory()), actions.liteRt.deviceMemory())
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                OfferCheck.Failed(ref.fileName, Problem.of(e))
            }
        }
    }

    fun dismissCheck() {
        checkJob?.cancel()
        check.value = OfferCheck.Idle
    }

    fun downloadChecked() = viewModelScope.launch {
        val ready = check.value as? OfferCheck.Ready ?: return@launch
        if (ready.fit == Fit.TooLarge || ready.offer.problem != null) return@launch
        actions.get(ready.offer)
        check.value = OfferCheck.Idle
    }

    fun pause(d: ActiveDownload) = actions.pause(d)
    fun resume(d: ActiveDownload) = viewModelScope.launch { actions.resume(d) }
    fun cancel(d: ActiveDownload) = actions.cancel(d)
    fun useMobileData(d: ActiveDownload) = actions.useMobileData(d)
    fun dismiss(d: ActiveDownload) = actions.dismiss(d)

    fun newChat(onOpen: (String) -> Unit) = viewModelScope.launch {
        val id = installedId() ?: return@launch
        onOpen(actions.newChat(id))
    }

    fun setDefault() = viewModelScope.launch {
        val id = installedId() ?: return@launch
        actions.setDefault(id)
        extra.update { it.copy(defaultModel = id, notice = UiText.Res(R.string.settings_ondevice_notice_default)) }
    }

    fun unload() = viewModelScope.launch {
        val ok = actions.unload()
        extra.update { it.copy(notice = UiText.Res(if (ok) R.string.settings_ondevice_notice_unloaded else R.string.settings_ondevice_notice_unload_busy)) }
    }

    /** "Try GPU again": GPU is first at the model's next load; a copy running on CPU now is unloaded for it. */
    fun retryGpu() = viewModelScope.launch {
        val id = installedId() ?: return@launch
        actions.engines.retryGpu(id)
        extra.update { it.copy(notice = UiText.Res(R.string.settings_ondevice_notice_gpu_retry)) }
    }

    fun benchmark() = viewModelScope.launch {
        val id = installedId() ?: return@launch
        runCatching { actions.engines.runBenchmark(id) } // failures show in the engine status
    }

    fun delete() = viewModelScope.launch {
        val id = installedId() ?: return@launch
        if (actions.delete(id)) {
            extra.update { it.copy(gone = key.value is ModelKey.Installed, notice = UiText.Res(R.string.settings_ondevice_notice_deleted)) }
        } else {
            extra.update { it.copy(notice = UiText.Res(R.string.settings_ondevice_notice_delete_busy)) }
        }
    }

    fun clearNotice() {
        extra.update { it.copy(notice = null) }
    }

    private fun detail(k: ModelKey, r: Remote, l: Local, sel: String?, memory: DeviceMemory): DetailUiState = when (k) {
        is ModelKey.LiteRt -> liteRtDetail(k, l, memory)
        is ModelKey.Catalog -> GgufCatalog.models.firstOrNull { it.id == k.id }?.let { catalogDetail(it, r, l, sel, memory) } ?: missing()
        is ModelKey.Installed -> l.gguf.firstOrNull { it.id == k.id }?.let { installedDetail(it, l, memory) } ?: missing()
        is ModelKey.Repo -> repoDetail(k, r, l, sel, memory)
    }

    private fun missing() = DetailUiState(loading = false, problem = Problem(UiText.Res(R.string.settings_ondevice_detail_gone), Problem.Kind.Other), gone = true)

    private fun liteRtDetail(k: ModelKey.LiteRt, l: Local, memory: DeviceMemory): DetailUiState {
        val m = OnDeviceCatalog.models.firstOrNull { it.id == k.id } ?: return missing()
        val check = MemoryGate.check(m.minRamGb, memory)
        val state = l.states[m.id] ?: ModelState.NotDownloaded
        val file = m.url.substringAfterLast('/')
        return DetailUiState(
            loading = false,
            info = ModelInfo(m.name, UiText.Plain("Google (LiteRT community)"), m.description, Engine.LiteRt, "Apache 2.0", "https://ai.google.dev/gemma/docs/gemma_4_license", null, null, true, UiText.Plain(m.url.substringAfter("huggingface.co/").substringBefore("/resolve"))),
            options = listOf(QuantOption(file, file, "LiteRT-LM", m.sizeBytes, null, liteRtFit(check, memory), m.sha256, null, recommended = true)),
            selected = file,
            download = liteRtDownloadUi(state, actions.liteRt.partialBytes(m.id), m.sizeBytes)?.let { ActiveDownload(k, m.id, m.name, Engine.LiteRt, it) },
            installed = if (state == ModelState.Ready) InstalledInfo(m.id, m.sizeBytes, null, null, null, null, null, m.sha256, true, null, false, true) else null,
        )
    }

    private fun catalogDetail(e: GgufCatalogEntry, r: Remote, l: Local, sel: String?, memory: DeviceMemory): DetailUiState {
        val ram = e.ramBytes(memory)
        val pinned = QuantOption(
            e.file, e.file, e.quant, e.sizeBytes, ram, ggufFit(ram, memory), e.sha256, null,
            steadyFit = ggufFit(ram, steadyMemory(memory)), background = e.backgroundWarning(memory),
        )
        val others = r.files.orEmpty().filter { it.path != e.file }.map { option(it, e.kvBytesPerToken, e.contextLength, memory) }
        val options = recommend(listOf(pinned) + others, preferred = e.file)
        val installed = l.gguf.firstOrNull { m -> m.sha256 != null && options.any { it.sha256 == m.sha256 } }
        return DetailUiState(
            loading = false,
            info = ModelInfo(e.name, UiText.Plain(e.repo.substringBefore('/')), e.description, Engine.LlamaCpp, e.licenseName, e.licenseUrl, e.sizeLabel, e.contextLength, e.callsTools, UiText.Res(R.string.settings_ondevice_detail_source_at, e.repo, e.revision.take(7))),
            options = options,
            optionsLoading = r.filesLoading,
            optionsProblem = r.filesProblem,
            selected = sel ?: preselect(options) ?: e.file,
            download = ggufDownload(l, options, ModelKey.Catalog(e.id)),
            installed = installed?.let { installedInfo(it, memory) },
        )
    }

    private fun installedDetail(m: GgufModel, l: Local, memory: DeviceMemory): DetailUiState = DetailUiState(
        loading = false,
        info = ModelInfo(m.name, m.source?.substringBefore('/')?.let(UiText::Plain) ?: UiText.Res(R.string.settings_ondevice_detail_imported), null, Engine.LlamaCpp, m.license, null, m.sizeLabel, m.contextTokens, m.callsTools, m.source?.let(UiText::Plain)),
        installed = installedInfo(m, memory),
        download = null,
    )

    private fun repoDetail(k: ModelKey.Repo, r: Remote, l: Local, sel: String?, memory: DeviceMemory): DetailUiState {
        val options = r.files.orEmpty().map { option(it, r.shape?.kvBytesPerToken, r.shape?.trainedContext, memory) }
        val withPick = recommend(options)
        val installed = l.gguf.firstOrNull { m -> m.sha256 != null && options.any { it.sha256 == m.sha256 } }
        return DetailUiState(
            loading = r.loading,
            problem = r.problem,
            info = ModelInfo(repoDisplayName(k.repo), UiText.Plain(k.repo.substringBefore('/')), null, Engine.LlamaCpp, r.repo?.license, "https://huggingface.co/${k.repo}", null, null, null, r.repo?.sha?.let { UiText.Res(R.string.settings_ondevice_detail_source_at, k.repo, it.take(7)) }),
            options = withPick,
            estimateLoading = r.shapeLoading,
            estimateRough = r.shapeFailed || (r.shape != null && r.shape.kvBytesPerToken == null),
            // Until the header says the model's KV cache, the figures use a stand-in: don't preselect on them.
            selected = sel ?: if (r.shapeLoading) null else preselect(withPick),
            download = ggufDownload(l, options, null),
            installed = installed?.let { installedInfo(it, memory) },
        )
    }

    private fun ggufDownload(l: Local, options: List<QuantOption>, key: ModelKey?): ActiveDownload? {
        val shas = options.mapNotNull { it.sha256 }.toSet()
        val d = l.downloads.firstOrNull { it.offer.sha256 in shas } ?: return null
        if (d.state is GgufDownloadState.Installed) return null // shown as installed instead
        return ActiveDownload(key, d.id, d.offer.name, Engine.LlamaCpp, d.state.toUi(), d.offer.verified)
    }

    private fun installedInfo(m: GgufModel, memory: DeviceMemory) = InstalledInfo(
        m.id, m.sizeBytes, m.ramBytes, m.architecture, m.quant, m.contextTokens, m.trainedContext, m.sha256, m.verified, m.source, m.loadCrashed, m.hasTemplate,
        background = m.backgroundWarning(memory),
    )

    companion object {
        /**
         * A Hub file as a choice. The KV cache depends on the model, not the file, so a catalogue entry's (or the
         * header's) applies to all its files. A null [kvPerToken] means it isn't known yet: [GgufMemory.FALLBACK_KV_BYTES_PER_TOKEN]
         * stands in, with an unknown [trained] context taken as the largest context Locus gives (16K).
         */
        fun option(f: HfFile, kvPerToken: Long?, trained: Int?, memory: DeviceMemory): QuantOption {
            val kv = kvPerToken ?: GgufMemory.FALLBACK_KV_BYTES_PER_TOKEN
            val context = trained ?: GgufMemory.CONTEXTS.first()
            // The file's quantisation decides how much of it llama.cpp repacks, so the context the import will choose.
            val chosen = GgufMemory.chooseContext(context, f.sizeBytes, kv, memory, f.quant)
            val ram = GgufMemory.estimate(f.sizeBytes, kv, chosen)
            // The kind's problem is core's, in English.
            val problem = GgufSources.kindProblem(f.kind)?.let(UiText::Plain)
                ?: if (f.sha256 == null) UiText.Res(R.string.settings_ondevice_detail_no_checksum) else null
            return QuantOption(
                f.path, f.fileName, f.quant, f.sizeBytes, ram, ggufFit(ram, memory), f.sha256, problem, kind = kindLabel(f.kind),
                steadyFit = ggufFit(ram, steadyMemory(memory)),
                background = GgufMemory.backgroundWarning(f.sizeBytes, f.quant, kv, chosen, memory),
            )
        }

        private fun kindLabel(kind: HfFileKind): UiText? = when (kind) {
            is HfFileKind.Split -> UiText.Res(R.string.settings_ondevice_kind_split, kind.part, kind.count)
            HfFileKind.Projector -> UiText.Res(R.string.settings_ondevice_kind_projector)
            HfFileKind.Draft -> UiText.Res(R.string.settings_ondevice_kind_draft)
            HfFileKind.Other -> UiText.Res(R.string.settings_ondevice_kind_other)
            HfFileKind.Model -> null
        }

        /**
         * The phone's memory as the pick sees it: Android's `lowMemory` is a moment's state (a camera or a game was
         * just in front), so it changes the warning shown but not which file is recommended (#674).
         */
        private fun steadyMemory(memory: DeviceMemory): DeviceMemory = memory.copy(lowMemory = false)

        /**
         * Marks the pre-selected file and lists the usable ones first, smallest to largest. The pick reads each
         * file's [QuantOption.steadyFit], which ignores Android's momentary low-memory flag, so it doesn't change
         * while the screen is open. A file "fits" when that verdict is [Fit.Fits] or [Fit.Unknown] (memory not
         * known). The pick is, in order:
         *
         * 1. [preferred] (a catalogue entry's pinned file), when usable and it fits;
         * 2. Q4_K_M, llama.cpp's usual balance of size and quality, when it fits;
         * 3. the largest file that fits, skipping unquantised F16/BF16/F32 files while a quantised one fits (token
         *    generation on a phone is memory-bandwidth-bound, so a 16-bit file is about twice as slow as Q8_0 for no
         *    practical quality gain);
         * 4. when nothing fits, [preferred] if it is only [Fit.Tight] (it loads; the warning row says it may be slow);
         * 5. else the smallest usable file (preselected by [preselect], but not marked recommended when it is too
         *    large to load).
         *
         * With the phone's memory unknown every file is [Fit.Unknown]; without a Q4_K_M the middle-sized quantised
         * file is picked rather than the largest. A file whose quantisation can't be told from its name counts as
         * unquantised for step 3 (it may be F16).
         *
         * The fit comes from [GgufMemory]: the weights are about the file's size (llama.cpp maps or repacks them), and the
         * F16 KV cache is `2 × n_layer × n_ctx × n_embd_k_gqa × 2` bytes. Sliding-window models (Gemma 3) need less
         * than that, so their figures overcount, which is the safe direction.
         */
        fun recommend(options: List<QuantOption>, preferred: String? = null): List<QuantOption> {
            val usable = options.filter { it.usable }
            val fits = usable.filter { it.steadyFit == Fit.Fits || it.steadyFit == Fit.Unknown }
            val quantised = fits.filter { o -> o.quant != null && UNQUANTISED.none { it.equals(o.quant, ignoreCase = true) } }
            val memoryUnknown = usable.isNotEmpty() && usable.all { it.steadyFit == Fit.Unknown }
            val pinned = usable.firstOrNull { preferred != null && it.path == preferred }
            val pick = pinned?.takeIf { it in fits }
                ?: fits.firstOrNull { it.quant.equals("Q4_K_M", ignoreCase = true) }
                ?: (if (memoryUnknown) quantised.ifEmpty { fits }.middleBySize() else quantised.ifEmpty { fits }.maxByOrNull { it.sizeBytes })
                ?: pinned?.takeIf { it.steadyFit == Fit.Tight }
                ?: usable.minByOrNull { it.sizeBytes }?.takeIf { it.steadyFit != Fit.TooLarge }
            return options.map { it.copy(recommended = it.path == pick?.path) }
                .sortedWith(compareBy({ !it.usable }, { it.sizeBytes }))
        }

        /** The file to preselect: the recommended one, else the smallest usable one (so its too-large note shows). */
        fun preselect(options: List<QuantOption>): String? =
            (options.firstOrNull { it.recommended } ?: options.filter { it.usable }.minByOrNull { it.sizeBytes })?.path

        private fun List<QuantOption>.middleBySize(): QuantOption? = sortedBy { it.sizeBytes }.getOrNull((size - 1) / 2)

        private val UNQUANTISED = listOf("F16", "BF16", "F32")
    }
}
