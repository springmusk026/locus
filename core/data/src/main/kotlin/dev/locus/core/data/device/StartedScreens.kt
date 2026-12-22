package dev.locus.core.data.device

/**
 * Whether any Locus screen is visible, from activity starts and stops ([dev.locus.core.model.DeviceState.uiHidden], #658): hidden means
 * no activity is started. Pure, so the counting is unit-tested; [AndroidDeviceConditions] feeds it from
 * `Application.ActivityLifecycleCallbacks`.
 *
 * It's created when the conditions singleton is first injected: in `Application.onCreate`, before any activity (the
 * app opened from the launcher), later with a screen already open, or in a process started for a scheduled run, which
 * never shows a screen. [visibleAtStart] says whether an activity it never saw may be started, from the process
 * lifecycle (`ProcessLifecycleOwner`, see [AndroidDeviceConditions]); the process's importance can't tell, since it is
 * already foreground in `Application.onCreate` (#810). A stop of an activity that started before then has no start
 * counted here; the count never goes below zero, so it ends at hidden. [processStopped] clears it too, for an
 * activity that had stopped already when the process lifecycle still said started.
 *
 * `TRIM_MEMORY_UI_HIDDEN` isn't used: it isn't sent while a foreground service keeps the process running (the Android
 * 18 beta notes), which is when a screen-off agent run happens.
 *
 * A stop with `isChangingConfigurations` (rotation, a theme or language change) is counted but doesn't make the
 * screens hidden: the new activity starts right after.
 */
internal class StartedScreens(visibleAtStart: Boolean) {
    private var started = 0

    /** An activity that started before this existed is (or may be) still started. */
    private var startedBefore = visibleAtStart

    /** Whether no screen is visible. */
    @get:Synchronized
    var hidden: Boolean = !visibleAtStart
        private set

    /** An activity started; returns [hidden] (false). */
    @Synchronized
    fun started(): Boolean {
        started++
        hidden = false
        return hidden
    }

    /** An activity stopped; returns [hidden]. */
    @Synchronized
    fun stopped(changingConfigurations: Boolean): Boolean {
        if (started > 0) started-- else startedBefore = false
        if (started == 0 && !startedBefore && !changingConfigurations) hidden = true
        return hidden
    }

    /**
     * The process lifecycle says no activity is started (`ProcessLifecycleOwner` ON_STOP, 700 ms after the last stop):
     * whatever started before this existed has stopped. Returns [hidden].
     */
    @Synchronized
    fun processStopped(): Boolean {
        startedBefore = false
        if (started == 0) hidden = true
        return hidden
    }
}
