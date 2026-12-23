package dev.locus.feature.settings.ondevice

import dev.locus.core.ondevice.RamWarning
import android.content.res.Resources
import androidx.annotation.StringRes
import dev.locus.core.designsystem.UiText
import dev.locus.core.ondevice.DeviceMemory
import dev.locus.core.ondevice.MemoryGate
import dev.locus.core.ondevice.ModelState
import dev.locus.core.ondevice.OnDeviceModel
import dev.locus.core.ondevice.RamCheck
import dev.locus.core.ondevice.gguf.BackgroundMemoryWarning
import dev.locus.core.ondevice.gguf.DownloadException
import dev.locus.core.ondevice.gguf.GgufCatalogEntry
import dev.locus.core.ondevice.gguf.GgufDownloadState
import dev.locus.core.ondevice.gguf.GgufDownloadText
import dev.locus.core.ondevice.gguf.GgufMemory
import dev.locus.core.ondevice.gguf.GgufOffer
import dev.locus.core.ondevice.gguf.HfError
import dev.locus.feature.settings.R
import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale

/*
 * What the on-device model screens show, as plain data and pure functions, so filtering, the fit
 * verdict, download states and the words TalkBack reads are unit-tested without Compose.
 */

/** The model a detail screen shows; [encode] is its route argument. */
sealed interface ModelKey {
    /** A LiteRT-LM catalogue model ([dev.locus.core.ondevice.OnDeviceCatalog]). */
    data class LiteRt(val id: String) : ModelKey
    /** A recommended GGUF file ([dev.locus.core.ondevice.gguf.GgufCatalog]). */
    data class Catalog(val id: String) : ModelKey
    /** A GGUF model on the phone ("gguf:…"). */
    data class Installed(val id: String) : ModelKey
    /** A Hugging Face repo found by search ("owner/name"). */
    data class Repo(val repo: String) : ModelKey

    fun encode(): String = when (this) {
        is LiteRt -> "litert:$id"
        is Catalog -> "catalog:$id"
        is Installed -> "installed:$id"
        is Repo -> "repo:$repo"
    }

    companion object {
        fun parse(value: String): ModelKey? {
            val kind = value.substringBefore(':', "")
            val rest = value.substringAfter(':', "").takeIf { it.isNotBlank() } ?: return null
            return when (kind) {
                "litert" -> LiteRt(rest)
                "catalog" -> Catalog(rest)
                "installed" -> Installed(rest)
                "repo" -> Repo(rest)
                else -> null
            }
        }
    }
}

/** Which runtime runs a model; shown as a badge. */
enum class Engine(val label: String) { LiteRt("LiteRT"), LlamaCpp("llama.cpp") }

/** How a model fits this phone's memory: its chip's label, and the words TalkBack reads in a row. */
enum class Fit(@param:StringRes val labelRes: Int, @param:StringRes val spokenRes: Int) {
    Fits(R.string.settings_ondevice_fitchip_fits, R.string.settings_ondevice_fitchip_fits_spoken),
    /** Runs, but may be slow or be stopped by Android: the existing "short on memory" warning. */
    Tight(R.string.settings_ondevice_fitchip_tight, R.string.settings_ondevice_fitchip_tight_spoken),
    /** Can't load at all: refused, as at load time. */
    TooLarge(R.string.settings_ondevice_fitchip_too_large, R.string.settings_ondevice_fitchip_too_large_spoken),
    /** The phone's memory couldn't be read. */
    Unknown(R.string.settings_ondevice_fitchip_unknown, R.string.settings_ondevice_fitchip_unknown_spoken),
}

/** The verdict for a GGUF model needing [ramBytes] (null: not known yet). */
fun ggufFit(ramBytes: Long?, memory: DeviceMemory): Fit = when {
    ramBytes == null || memory.totalBytes <= 0 -> Fit.Unknown
    GgufMemory.tooLarge(ramBytes, memory) -> Fit.TooLarge
    GgufMemory.warning("", ramBytes, memory) != null -> Fit.Tight
    else -> Fit.Fits
}

/** The verdict for a LiteRT-LM model: below its memory minimum is a warning, never a refusal ([MemoryGate]). */
fun liteRtFit(check: RamCheck, memory: DeviceMemory): Fit = when {
    memory.totalBytes <= 0 -> Fit.Unknown
    check.warn -> Fit.Tight
    else -> Fit.Fits
}

/** A model that can be downloaded, from either catalogue. */
data class DiscoverItem(
    val key: ModelKey,
    val name: String,
    val publisher: String,
    val description: String,
    val engine: Engine,
    val sizeBytes: Long,
    val ramBytes: Long?,
    val fit: Fit,
    val tools: Boolean,
    val license: String,
    val quant: String?,
    val params: String?,
    /** The sentence shown before a download that doesn't fit well, or null: a GGUF file's, in core's English. */
    val warning: String?,
    /** A catalogue model's memory warning as data, which the screen words ([warning] is its English). */
    val ramWarning: RamWarning? = null,
    /**
     * [fit] without Android's momentary low-memory flag: the phone's memory as it stays (#674). The "Fits this phone"
     * filter and the suggestions read it, so a moment of low memory warns on the rows but hides nothing.
     */
    val steadyFit: Fit = fit,
    /** A GGUF file over Google Play's background memory limit on this phone ([GgufMemory.backgroundWarning]); a note, never a block. */
    val background: BackgroundMemoryWarning? = null,
) {
    val small: Boolean get() = sizeBytes < SMALL_BYTES

    companion object {
        const val SMALL_BYTES = 1_000_000_000L

        fun of(m: OnDeviceModel, check: RamCheck, memory: DeviceMemory) = DiscoverItem(
            key = ModelKey.LiteRt(m.id),
            name = m.name,
            publisher = "Google (LiteRT community)",
            description = m.description,
            engine = Engine.LiteRt,
            sizeBytes = m.sizeBytes,
            ramBytes = null,
            fit = liteRtFit(check, memory),
            tools = m.callsTools,
            license = "Apache 2.0",
            quant = null,
            params = null,
            warning = MemoryGate.warning(m.name, check),
            ramWarning = MemoryGate.warningOf(check),
            steadyFit = steady(memory).let { liteRtFit(MemoryGate.check(m.minRamGb, it), it) },
        )

        fun of(e: GgufCatalogEntry, memory: DeviceMemory): DiscoverItem {
            val ram = e.ramBytes(memory)
            return DiscoverItem(
                key = ModelKey.Catalog(e.id),
                name = e.name,
                publisher = e.repo.substringBefore('/'),
                description = e.description,
                engine = Engine.LlamaCpp,
                sizeBytes = e.sizeBytes,
                ramBytes = ram,
                fit = ggufFit(ram, memory),
                tools = e.callsTools,
                license = e.licenseName.substringBefore(" ("),
                quant = e.quant,
                params = e.sizeLabel,
                warning = GgufMemory.warning(e.name, ram, memory),
                steadyFit = steady(memory).let { ggufFit(e.ramBytes(it), it) },
                background = e.backgroundWarning(memory),
            )
        }

        /** [memory] as it stays: Android's low-memory flag is a moment's state (a camera or a game was just in front). */
        private fun steady(memory: DeviceMemory) = memory.copy(lowMemory = false)
    }
}

/** The Discover filter chips. Fits is on by default: a list of models the phone can't run helps nobody. */
data class DiscoverFilters(
    val fitsOnly: Boolean = true,
    val toolsOnly: Boolean = false,
    val smallOnly: Boolean = false,
    /** Null: both engines. */
    val engine: Engine? = null,
) {
    fun apply(items: List<DiscoverItem>): List<DiscoverItem> = items.filter { i ->
        (!fitsOnly || i.steadyFit == Fit.Fits || i.steadyFit == Fit.Unknown) &&
            (!toolsOnly || i.tools) &&
            (!smallOnly || i.small) &&
            (engine == null || i.engine == engine)
    }

    val any: Boolean get() = fitsOnly || toolsOnly || smallOnly || engine != null
}

/** The first [count] picks that fit, smallest first after the best fits: the empty state's suggestions. */
fun topPicks(items: List<DiscoverItem>, count: Int = 3): List<DiscoverItem> =
    items.filter { it.steadyFit == Fit.Fits || it.steadyFit == Fit.Unknown }.filter { it.tools }.sortedBy { it.sizeBytes }.let { fitting ->
        // Spread across sizes: smallest, middle, largest that fits.
        if (fitting.size <= count) fitting else listOf(fitting.first(), fitting[fitting.size / 2], fitting.last())
    }

/** A download's state as the screens show it, for both engines. */
sealed interface DownloadUi {
    val bytes: Long
    val total: Long?

    data class Waiting(override val bytes: Long, override val total: Long?, val wifiOnly: Boolean) : DownloadUi {
        /** Stopped part way on any network (the connection dropped, or a retry is due): waiting for a connection, not to start. */
        val forConnection: Boolean get() = !wifiOnly && bytes > 0

        /** What TalkBack hears for this row of [name]. */
        fun announcement(res: Resources, name: String): String = res.getString(
            when {
                wifiOnly -> R.string.settings_ondevice_announce_waiting_wifi
                forConnection -> R.string.settings_ondevice_announce_waiting_connection
                else -> R.string.settings_ondevice_announce_waiting
            },
            name,
        )
    }
    data class Running(override val bytes: Long, override val total: Long?, val bytesPerSecond: Long? = null, val etaSeconds: Long? = null) : DownloadUi
    data class Paused(override val bytes: Long, override val total: Long?) : DownloadUi
    data class Verifying(override val total: Long?) : DownloadUi { override val bytes: Long get() = total ?: 0 }
    data class Failed(override val bytes: Long, override val total: Long?, val message: String, val retryable: Boolean) : DownloadUi
    /** [existing]: the file was already on the phone; nothing new was stored. */
    data class Done(val modelId: String, val sha256: String?, val verified: Boolean, val existing: Boolean = false) : DownloadUi {
        override val bytes: Long get() = 0
        override val total: Long? get() = null
    }

    /** 0..1, or null when the size isn't known. */
    val fraction: Float? get() = total?.takeIf { it > 0 }?.let { (bytes.toDouble() / it).toFloat().coerceIn(0f, 1f) }
}

fun GgufDownloadState.toUi(): DownloadUi = when (this) {
    is GgufDownloadState.Queued -> DownloadUi.Waiting(bytes, total, wifiOnly)
    is GgufDownloadState.Running -> DownloadUi.Running(bytes, total, bytesPerSecond, etaSeconds)
    is GgufDownloadState.Paused -> DownloadUi.Paused(bytes, total)
    GgufDownloadState.Verifying -> DownloadUi.Verifying(null)
    is GgufDownloadState.Failed -> DownloadUi.Failed(bytes, total, message, retryable)
    is GgufDownloadState.Installed -> DownloadUi.Done(modelId, sha256, verified, existing)
}

/** A LiteRT-LM model's download, or null when there's none to show (not started, or done). [partial]: bytes of a stopped one. */
fun liteRtDownloadUi(state: ModelState, partial: Long, size: Long): DownloadUi? = when (state) {
    // waiting is set while the job waits for its network or its next try; a running job's progress clears it.
    is ModelState.Downloading -> if (state.waiting) {
        DownloadUi.Waiting(state.bytes, state.total, state.wifiOnly)
    } else {
        DownloadUi.Running(state.bytes, state.total, state.bytesPerSecond, state.etaSeconds)
    }
    ModelState.Verifying -> DownloadUi.Verifying(size)
    is ModelState.Failed -> DownloadUi.Failed(partial, size, state.message, retryable = true)
    ModelState.NotDownloaded -> if (partial > 0) DownloadUi.Paused(partial, size) else null
    ModelState.Ready -> null
}

/**
 * A download in progress (or stopped, failed or just finished), pinned above the lists. [id] is what
 * pause, resume and cancel take; [key] is the detail it opens, null for a URL download still running.
 */
data class ActiveDownload(val key: ModelKey?, val id: String, val name: String, val engine: Engine, val ui: DownloadUi, val verified: Boolean = true)

/** A model on the phone. */
data class InstalledItem(
    val key: ModelKey,
    /** The on-device model id chats store. */
    val modelId: String,
    val name: String,
    val engine: Engine,
    val sizeBytes: Long,
    val tools: Boolean,
    /** Idle, Loading, Replying, Loaded, or that it ran out of memory last time. */
    val state: UiText,
    val fit: Fit,
    val inUse: Boolean = false,
)

/** "1.3 GB", kept on one line, with [locale]'s decimal separator. */
fun gb(bytes: Long, locale: Locale = Locale.getDefault()): String {
    val number = NumberFormat.getNumberInstance(locale).apply {
        minimumFractionDigits = 1
        maximumFractionDigits = 1
        roundingMode = RoundingMode.HALF_UP
        isGroupingUsed = false
    }
    return number.format(bytes / 1e9) + GgufDownloadText.NBSP + "GB"
}

/**
 * A download's status in two lines, so a figure never breaks at 200% font: how much ("0.8 / 1.9 GB"),
 * then speed and time left ("5.0 MB/s · 4 min left") or what it's waiting for.
 */
fun statusLines(res: Resources, ui: DownloadUi): String = when (ui) {
    // The amount and rate are core's (GgufDownloadText), in the app's language as the notification says them.
    is DownloadUi.Running -> listOfNotNull(GgufDownloadText.amount(res, ui.bytes, ui.total), GgufDownloadText.rate(res, ui.bytesPerSecond, ui.etaSeconds)).joinToString("\n")
    // Nothing downloaded yet: the size alone, not "0.0 / 2.6 GB".
    is DownloadUi.Waiting -> (if (ui.bytes > 0) GgufDownloadText.amount(res, ui.bytes, ui.total) else ui.total?.let { gb(it, res.configuration.locales[0]) } ?: "") +
        (if (ui.bytes > 0 || ui.total != null) "\n" else "") +
        res.getString(
            when {
                ui.wifiOnly -> R.string.settings_ondevice_status_waiting_wifi
                ui.forConnection -> R.string.settings_ondevice_status_waiting_connection
                else -> R.string.settings_ondevice_status_waiting
            },
        )
    is DownloadUi.Paused -> GgufDownloadText.amount(res, ui.bytes, ui.total) + "\n" + res.getString(R.string.settings_ondevice_status_paused)
    else -> ""
}

/** "Qwen3.5 2B, 1.3 GB, fits this phone, supports tools, Get": a row read as one item. */
fun spokenRow(res: Resources, name: String, sizeBytes: Long?, fit: Fit?, tools: Boolean?, action: String?): String = listOfNotNull(
    name,
    sizeBytes?.let { gb(it, res.configuration.locales[0]) }?.replace('\u00A0', ' '),
    fit?.let { res.getString(it.spokenRes) },
    tools?.let { res.getString(if (it) R.string.settings_ondevice_spoken_tools else R.string.settings_ondevice_spoken_chat_only) },
    action,
).joinToString(res.getString(R.string.settings_ondevice_spoken_separator))

/** The step a download announcement is at: every 10 %, so TalkBack isn't flooded. */
fun announceStep(fraction: Float?): Int? = fraction?.let { (it * 10).toInt().coerceIn(0, 10) * 10 }

/**
 * How a Hub call or a check failed, so the screen can say what to do. [message] is the Hub client's
 * own (core, English) or ours.
 */
data class Problem(val message: UiText, val kind: Kind) {
    enum class Kind { Offline, RateLimited, Gated, Other }

    @get:StringRes
    val titleRes: Int? get() = when (kind) {
        Kind.Offline -> R.string.settings_ondevice_problem_offline
        Kind.RateLimited -> R.string.settings_ondevice_problem_rate_limited
        Kind.Gated -> R.string.settings_ondevice_problem_gated
        Kind.Other -> null
    }

    /** What to do about a gated repo: the user can't sign in from Locus yet. */
    @get:StringRes
    val adviceRes: Int? get() = if (kind == Kind.Gated) R.string.settings_ondevice_problem_gated_advice else null

    companion object {
        fun of(e: Throwable): Problem = when (e) {
            is HfError.Offline -> Problem(UiText.Plain(e.message.orEmpty()), Kind.Offline)
            is HfError.RateLimited -> Problem(rateLimitedText(e.retryAfterSeconds), Kind.RateLimited)
            is HfError.Gated -> Problem(UiText.Res(R.string.settings_ondevice_hub_gated, e.repo), Kind.Gated)
            // The download's message is core's English: "No connection…" means offline.
            is DownloadException -> Problem(UiText.Plain(e.message.orEmpty()), if (e.retryable && e.message?.startsWith("No connection") == true) Kind.Offline else Kind.Other)
            is HfError.NotFound -> Problem(UiText.Res(R.string.settings_ondevice_hub_not_found, e.what), Kind.Other)
            is HfError.Http -> Problem(UiText.Res(R.string.settings_ondevice_hub_http, e.code), Kind.Other)
            is HfError.Malformed -> Problem(UiText.Res(R.string.settings_ondevice_hub_malformed, e.detail), Kind.Other)
            else -> Problem(UiText.Res(R.string.settings_ondevice_problem_other, e.message ?: e::class.simpleName.toString()), Kind.Other)
        }

        /** [HfError.RateLimited]'s message in the app's language, with how long to wait ([HfHub.waitLabel]'s split). */
        private fun rateLimitedText(seconds: Long?): UiText = when {
            seconds == null -> UiText.Res(R.string.settings_ondevice_hub_rate_limited)
            seconds < SECONDS_SHOWN_UNDER -> UiText.Res(R.string.settings_ondevice_hub_rate_limited_wait, UiText.Plural(R.plurals.settings_ondevice_hub_wait_seconds, seconds.toInt()))
            else -> ((seconds + SECONDS_PER_MINUTE - 1) / SECONDS_PER_MINUTE).toInt().let {
                UiText.Res(R.string.settings_ondevice_hub_rate_limited_wait, UiText.Plural(R.plurals.settings_ondevice_hub_wait_minutes, it))
            }
        }

        /** Below this a wait is said in seconds, as [dev.locus.core.ondevice.gguf.HfHub.waitLabel] does. */
        private const val SECONDS_SHOWN_UNDER = 90L
        private const val SECONDS_PER_MINUTE = 60L
    }
}

/** A file being looked at before download (a pasted URL, a search result's file): its header read, then confirm. */
sealed interface OfferCheck {
    data object Idle : OfferCheck
    data class Checking(val label: String) : OfferCheck
    /** [background]: the file goes over Google Play's background memory limit on this phone, a note beside [warning]. */
    data class Ready(val offer: GgufOffer, val warning: String?, val fit: Fit, val background: BackgroundMemoryWarning? = null) : OfferCheck
    data class Failed(val label: String, val problem: Problem) : OfferCheck

    companion object {
        fun ready(offer: GgufOffer, memory: DeviceMemory) =
            Ready(
                offer,
                offer.ramBytes?.let { GgufMemory.warning(offer.name, it, memory) },
                ggufFit(offer.ramBytes, memory),
                offer.anonymousBytes?.let { GgufMemory.overBackgroundLimit(it, memory) },
            )
    }
}

/** What's wrong with a pasted address before it's checked online; null when it can be tried. */
@StringRes
fun urlWarning(url: String): Int? {
    val u = url.trim()
    if (u.isEmpty()) return null
    return when {
        u.startsWith("http://", ignoreCase = true) -> R.string.settings_ondevice_url_warning_http
        !u.startsWith("https://", ignoreCase = true) -> R.string.settings_ondevice_url_warning_full
        u.contains(' ') -> R.string.settings_ondevice_url_warning_spaces
        else -> null
    }
}
