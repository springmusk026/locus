package dev.locus.core.data.device

import android.app.ActivityManager

/**
 * Whether any Locus screen is visible, from activity starts and stops ([dev.locus.core.model.DeviceState.uiHidden], #658): hidden means
 * no activity is started. Pure, so the counting is unit-tested; [AndroidDeviceConditions] feeds it from
 * `Application.ActivityLifecycleCallbacks`.
 *
 * It's created when the conditions singleton is first injected, which can be after an activity has started (the
 * app opened normally) or with none at all (a process started for a scheduled run, which never shows a screen).
 * [visibleAtStart] says which, from `ActivityManager.getMyMemoryState` ([visibleFromImportance]). A stop of an
 * activity that started before then has no start counted here; the count never goes below zero, so it ends at hidden.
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

    companion object {
        /**
         * Whether a process of this [importance] (`ActivityManager.RunningAppProcessInfo.importance`) shows a screen:
         * foreground or visible. A foreground service (`IMPORTANCE_FOREGROUND_SERVICE`) or anything lower doesn't.
         */
        fun visibleFromImportance(importance: Int): Boolean =
            importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
                importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
    }
}
