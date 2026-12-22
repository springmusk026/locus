package dev.locus.core.markdown

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Bundle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/*
 * The picture caches this module keeps for the whole process (Mermaid diagrams and their WebView, artifact
 * snapshots) are released once no Locus screen is visible (#658). From 2027-02-15 Google Play counts bitmap memory and
 * an app's anonymous memory in the background and in a foreground service, which is where a screen-off agent run
 * keeps the process. `TRIM_MEMORY_UI_HIDDEN` can't drive this: it isn't sent while a foreground service keeps the
 * process running (the Android 18 beta notes). So the trigger is the last started activity stopping, counted the way
 * core/data's `StartedScreens` counts for the idle unload (this module can't depend on core/data, hence its own count).
 */

/** What to do when the last screen stops ([onHidden]) and when one starts again ([onShown]). */
internal class ScreenHook(val onHidden: () -> Unit, val onShown: () -> Unit = {})

/**
 * Started activities counted, calling the hooks as the count crosses zero. [visibleAtStart]: an activity was (or may
 * be) started before counting began, from `getMyMemoryState`; its stop has no start counted here, so the count never
 * goes below zero and that stop still means hidden. A stop with `isChangingConfigurations` (rotation) isn't hidden:
 * the new activity starts right after. Pure, so it's unit-tested.
 */
internal class ScreenHooks(visibleAtStart: Boolean) {
    private val hooks = ArrayList<ScreenHook>()
    private var started = 0
    private var startedBefore = visibleAtStart
    private var hidden = !visibleAtStart

    @Synchronized
    fun add(hook: ScreenHook) {
        hooks += hook
    }

    fun started() {
        val shown = synchronized(this) {
            started++
            hidden.also { hidden = false }
        }
        if (shown) synchronized(this) { hooks.toList() }.forEach { it.onShown() }
    }

    fun stopped(changingConfigurations: Boolean) {
        val gone = synchronized(this) {
            if (started > 0) started-- else startedBefore = false
            val now = started == 0 && !startedBefore && !changingConfigurations
            (now && !hidden).also { if (now) hidden = true }
        }
        if (gone) synchronized(this) { hooks.toList() }.forEach { it.onHidden() }
    }
}

/** The process's [ScreenHooks], fed from `Application.ActivityLifecycleCallbacks` registered on first use. */
internal object ScreenRelease {
    private var hooks: ScreenHooks? = null

    /** Calls [hook] from now on; the first call registers the callbacks, seeded from this process's importance. */
    @Synchronized
    fun watch(context: Context, hook: ScreenHook) {
        val existing = hooks
        if (existing != null) return existing.add(hook)
        val app = context.applicationContext as? Application ?: return
        val now = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState)
        val visible = now.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
            now.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
        val created = ScreenHooks(visible).also { it.add(hook) }
        hooks = created
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) = created.started()
            override fun onActivityStopped(activity: Activity) = created.stopped(activity.isChangingConfigurations)
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}

/**
 * A release that must wait for [mutex] (a Mermaid render in progress): [request] runs the action once the mutex is
 * free, so a render that ends after the screens went away doesn't leave its WebView alive; [cancel] drops a waiting
 * one (a screen came back). A new request replaces a waiting one.
 */
internal class LockedRelease(private val scope: CoroutineScope, private val mutex: Mutex) {
    private var job: Job? = null

    @Synchronized
    fun request(action: () -> Unit) {
        job?.cancel()
        job = scope.launch { mutex.withLock { action() } }
    }

    @Synchronized
    fun cancel() {
        job?.cancel()
        job = null
    }
}
