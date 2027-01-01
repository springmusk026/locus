package dev.locus.core.model

import kotlinx.serialization.Serializable

/**
 * Android's thermal status (`PowerManager.THERMAL_STATUS_*`, API 29), in the same order and with the
 * same numbers, so [fromAndroid] is an index. See docs/design/battery-thermal.md.
 */
enum class ThermalLevel(val label: String) {
    NONE("Normal temperature"),
    LIGHT("Slightly warm"),
    MODERATE("Warm"),
    SEVERE("Hot"),
    CRITICAL("Very hot"),
    EMERGENCY("Overheating"),
    SHUTDOWN("Overheating");

    companion object {
        /** From `PowerManager.getCurrentThermalStatus()`; an unknown higher value counts as the highest. */
        fun fromAndroid(status: Int): ThermalLevel = when {
            status < 0 -> NONE
            status >= entries.size -> SHUTDOWN
            else -> entries[status]
        }
    }
}

/** The network Android routes this app's traffic over by default. */
enum class NetworkKind { NONE, METERED, UNMETERED }

/**
 * What the phone is like right now, as `DeviceConditions` (core/llm) sources
 * report it: heat, battery, battery saver, network and memory pressure. Pure data, so every decision
 * made from it ([PowerPolicy]) is a plain function and unit-tested.
 */
data class DeviceState(
    val thermal: ThermalLevel = ThermalLevel.NONE,
    /** 0..100, or null when unknown. */
    val batteryPercent: Int? = null,
    val charging: Boolean = false,
    /** Battery saver (`PowerManager.isPowerSaveMode`). */
    val powerSave: Boolean = false,
    val network: NetworkKind = NetworkKind.UNMETERED,
    /** Android said memory is short (`onTrimMemory` / `onLowMemory`, or `ActivityManager.MemoryInfo.lowMemory`). */
    val lowMemory: Boolean = false,
    /**
     * No Locus screen is visible: no activity is started (counted from activity starts and stops, not from
     * `TRIM_MEMORY_UI_HIDDEN`, which a foreground service suppresses). Once the screens are watched, a process is hidden
     * until its first activity starts, so one started for a scheduled run stays hidden. Only the idle unload reads it
     * ([PowerPolicy.idleUnloadAt]); Settings doesn't show it ([PowerPolicy.describe]).
     */
    val uiHidden: Boolean = false,
    /** The phone's screen is on, whatever it shows (`PowerManager.isInteractive`). Only [PowerPolicy.awakeTime]'s callers read it. */
    val screenOn: Boolean = true,
) {
    /** Keeping the processor awake now takes from the day's screen-off time: on the charger or with the screen on it doesn't (docs/design/stay-awake.md). */
    val usesScreenOffTime: Boolean get() = !screenOn && !charging

    /** Hot enough that Android is throttling (SEVERE and above). */
    val hot: Boolean get() = thermal >= ThermalLevel.SEVERE

    /** Hot enough to stop on-device generation (CRITICAL and above). */
    val critical: Boolean get() = thermal >= ThermalLevel.CRITICAL
}

/**
 * When a scheduled task may run, as WorkManager constraints (core/data `TaskConstraints`). A run that
 * finds them unmet waits; one already running when they stop holding is stopped and retried later.
 */
@Serializable
data class TaskConditions(
    val requiresCharging: Boolean = false,
    /** Wi-Fi or another unmetered network (`NetworkType.UNMETERED`). */
    val unmeteredOnly: Boolean = false,
    /** Not while Android says the battery is low (`setRequiresBatteryNotLow`). */
    val batteryNotLow: Boolean = true,
) {
    /** The conditions set, in the order [summary] names them; charging makes "battery not low" go without saying. */
    val parts: List<TaskCondition>
        get() = listOfNotNull(
            TaskCondition.CHARGING.takeIf { requiresCharging },
            TaskCondition.UNMETERED.takeIf { unmeteredOnly },
            TaskCondition.BATTERY_NOT_LOW.takeIf { batteryNotLow && !requiresCharging },
        )

    /** "Only when charging, on Wi-Fi", "Only while the battery isn't low", or "Any time" when none is set: [parts] in English. */
    val summary: String
        get() = parts.let { parts -> if (parts.isEmpty()) "Any time" else "Only " + parts.joinToString(", ") { it.english } }

    companion object {
        /** What tasks scheduled before these options existed have: just a network connection. */
        val LEGACY = TaskConditions(requiresCharging = false, unmeteredOnly = false, batteryNotLow = false)
    }
}

/** One of a task's run conditions ([TaskConditions.parts]); the Tasks screen words it, [english] is for logs. */
enum class TaskCondition(val english: String) {
    CHARGING("when charging"),
    UNMETERED("on Wi-Fi"),
    BATTERY_NOT_LOW("while the battery isn't low"),
}

/** Settings → Battery & heat. */
@Serializable
data class PowerSettings(
    /** Hold non-urgent background work (titles, follow-ups, lessons, catalogue refresh) while hot or in battery saver. */
    val deferWhenHot: Boolean = true,
    /** Ask before an on-device reply while hot or in battery saver. */
    val warnOnDevice: Boolean = true,
    /** What a new scheduled task starts with. */
    val taskDefaults: TaskConditions = TaskConditions(),
    /** Download on-device models (gigabytes) only on Wi-Fi or another unmetered network. */
    val downloadsUnmeteredOnly: Boolean = true,
    /** Runs keep the processor awake with the screen off past the day's usual limit ([AwakeTime.LONG]). */
    val longRuns: Boolean = false,
)

/** How much time a run may keep the processor awake with the screen off (docs/design/stay-awake.md). */
enum class AwakeTime {
    /** The day's usual limit, which keeps Locus under what Android vitals calls excessive. */
    DAILY,

    /** The longer limit the user allowed, in Settings or for the run going on. */
    LONG,

    /** Plugged in: no daily limit. Android vitals doesn't count it either. */
    CHARGING,
}

/** Why non-urgent work is on hold. */
enum class PauseReason(val chip: String, val why: String) {
    HOT("Paused: phone is hot", "The phone is hot"),
    POWER_SAVE("Paused: battery saver", "Battery saver is on"),
}

/** Before an on-device reply: why to hold off. [fewerThreads]: light mode would also run the CPU engine on fewer threads (not on GPU). */
data class LocalWarning(val reason: PauseReason, val thermal: ThermalLevel, val fewerThreads: Boolean)

/** Every battery and heat decision, from [DeviceState] and [PowerSettings]. Pure; see docs/design/battery-thermal.md. */
object PowerPolicy {
    /** An idle on-device model is unloaded after this long normally (it holds 2.6–3.7 GB). */
    const val IDLE_UNLOAD_MS = 10 * 60_000L

    /** ... in battery saver or while hot. */
    const val IDLE_UNLOAD_SAVING_MS = 2 * 60_000L

    /** ... when Android reports memory is short. Not zero: an agent between two steps would reload it at once. */
    const val IDLE_UNLOAD_LOW_MEMORY_MS = 20_000L

    /**
     * ... once no Locus screen is visible ([DeviceState.uiHidden]), counted from whichever came last, the model going
     * idle, the last agent run using it ending, or the last screen being hidden ([idleUnloadAt]): after a screen-off
     * agent or scheduled run, or once the user leaves the app. From 2027-02-15 Google Play counts an app's anonymous memory (RSS + swap) in the background and in
     * the foreground-service state against a per-RAM-tier limit (1–2 GB), and a loaded GGUF model's repacked weights are
     * anonymous (docs/design/llamacpp.md, "Memory"; #658). A minute, not zero, so an agent between two steps keeps it.
     */
    const val IDLE_UNLOAD_HIDDEN_MS = 60_000L

    /**
     * `getThermalHeadroom` at or above this means Android forecasts severe throttling; treated as hot
     * even before the status changes (ADPF: act on headroom before the status changes).
     */
    const val HEADROOM_SEVERE = 1.0f

    /**
     * Once background work is held for heat, it stays held this long after the phone drops below SEVERE
     * while it's still MODERATE ([coolingDown]); below MODERATE it's released at once. Without it a phone
     * flapping between MODERATE and SEVERE released everything at each dip, which heated it again.
     */
    const val HOT_RELEASE_AFTER_MS = 60_000L

    /**
     * Still warm enough (MODERATE and above, with deferral on) that work held for heat waits
     * [HOT_RELEASE_AFTER_MS] before it's released, instead of at once.
     */
    fun coolingDown(state: DeviceState, settings: PowerSettings): Boolean =
        settings.deferWhenHot && state.thermal >= ThermalLevel.MODERATE

    /** Whether to hold non-urgent background work, and why; null to run it now. Heat wins over battery saver. */
    fun deferReason(state: DeviceState, settings: PowerSettings): PauseReason? = when {
        !settings.deferWhenHot -> null
        state.hot -> PauseReason.HOT
        state.powerSave -> PauseReason.POWER_SAVE
        else -> null
    }

    /**
     * The warning before a long on-device reply: at SEVERE or above (or a headroom forecast of severe
     * throttling), or in battery saver. Null to go ahead.
     */
    fun localWarning(state: DeviceState, settings: PowerSettings, headroom: Float? = null, onGpu: Boolean? = null): LocalWarning? {
        if (!settings.warnOnDevice) return null
        val forecastHot = headroom != null && !headroom.isNaN() && headroom >= HEADROOM_SEVERE
        val thermal = if (forecastHot && state.thermal < ThermalLevel.SEVERE) ThermalLevel.SEVERE else state.thermal
        val reason = when {
            thermal >= ThermalLevel.SEVERE -> PauseReason.HOT
            state.powerSave -> PauseReason.POWER_SAVE
            else -> return null
        }
        // Light mode caps the reply's length on any backend; fewer CPU threads only matter on a CPU engine.
        return LocalWarning(reason, thermal, fewerThreads = onGpu == false)
    }

    /** At or below this, Android warns that the battery is low (AOSP's `config_lowBatteryWarningLevel`). */
    const val LOW_BATTERY_PERCENT = 20

    /**
     * How long runs may keep the processor awake with the screen off now. [allowed]: the user lifted the daily limit, in
     * Settings or for this run. More than the daily limit is for a phone that can spare it: never while it's hot, and on
     * battery not in battery saver or with the battery low. Within the daily limit none of these matter, as before: the
     * user started the run and its notification is up.
     */
    fun awakeTime(state: DeviceState, allowed: Boolean): AwakeTime {
        val low = (state.batteryPercent ?: FULL_PERCENT) <= LOW_BATTERY_PERCENT
        return when {
            state.hot -> AwakeTime.DAILY
            state.charging -> AwakeTime.CHARGING
            allowed && !state.powerSave && !low -> AwakeTime.LONG
            else -> AwakeTime.DAILY
        }
    }

    private const val FULL_PERCENT = 100

    /** Stop an on-device reply now (keeping what it wrote): CRITICAL and above. */
    fun stopLocalGeneration(state: DeviceState): Boolean = state.critical

    /**
     * How long an idle on-device model stays loaded: memory short, then no screen visible, then saver or heat, else
     * 10 minutes. The unloader uses [idleUnloadAt], which counts the hidden minute from when the screens were hidden,
     * and sets no time at all while an agent run that used the model is still going, unless memory is short.
     */
    fun idleUnloadMs(state: DeviceState): Long = when {
        state.lowMemory -> IDLE_UNLOAD_LOW_MEMORY_MS
        state.uiHidden -> IDLE_UNLOAD_HIDDEN_MS
        state.powerSave || state.hot -> IDLE_UNLOAD_SAVING_MS
        else -> IDLE_UNLOAD_MS
    }

    /**
     * When (on the same clock as [idleSince] and [hiddenSince]) an on-device model idle since [idleSince] is unloaded.
     * Memory short: [IDLE_UNLOAD_LOW_MEMORY_MS] after it went idle. No screen visible since [hiddenSince]: a minute
     * ([IDLE_UNLOAD_HIDDEN_MS]) after whichever came later, going idle or being hidden, but never later than the wait it
     * would have with a screen visible, so a model idle for two minutes is unloaded a minute after the user leaves, not
     * at once, and one idle for nine and a half at the usual ten. Otherwise [idleUnloadMs] after it went idle.
     */
    fun idleUnloadAt(state: DeviceState, idleSince: Long, hiddenSince: Long?): Long {
        if (state.lowMemory || !state.uiHidden) return idleSince + idleUnloadMs(state)
        val visible = idleSince + idleUnloadMs(state.copy(uiHidden = false))
        return minOf(visible, maxOf(idleSince, hiddenSince ?: idleSince) + IDLE_UNLOAD_HIDDEN_MS)
    }

    /**
     * As above, for a model agent runs may still be using (#811). While one that used it is still going ([inUse]),
     * whatever it waits on (a long tool call, a live wait for an approval, a question to the user), the model isn't
     * idle: null, no time is set. Once the last one has ended, at [usedUntil], the idle time counts from then if that
     * came after [idleSince], so the hidden minute starts at the run's end. Memory short: [IDLE_UNLOAD_LOW_MEMORY_MS]
     * after it stopped generating, even mid-run.
     */
    fun idleUnloadAt(state: DeviceState, idleSince: Long, hiddenSince: Long?, inUse: Boolean, usedUntil: Long?): Long? = when {
        state.lowMemory -> idleSince + IDLE_UNLOAD_LOW_MEMORY_MS
        inUse -> null
        else -> idleUnloadAt(state, maxOf(idleSince, usedUntil ?: idleSince), hiddenSince)
    }

    /** Suggest stopping Linux services (never stop them automatically): CRITICAL and above, with some running. */
    fun suggestStoppingServices(state: DeviceState, running: Int): Boolean = state.critical && running > 0

    /** "Hot · 41% · battery saver · mobile data": what Settings shows. */
    fun describe(state: DeviceState): String = listOfNotNull(
        state.thermal.label,
        state.batteryPercent?.let { "$it%" + if (state.charging) ", charging" else "" },
        "battery saver".takeIf { state.powerSave },
        when (state.network) {
            NetworkKind.NONE -> "offline"
            NetworkKind.METERED -> "metered network"
            NetworkKind.UNMETERED -> "Wi-Fi"
        },
        "memory low".takeIf { state.lowMemory },
    ).joinToString(" · ")
}
