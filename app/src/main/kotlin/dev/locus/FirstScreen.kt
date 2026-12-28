package dev.locus

import android.app.ActivityManager
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.FullyDrawnReporter
import androidx.activity.FullyDrawnReporterOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps Android's start window (the splash screen from Android 12) in front of [activity] until its first screen has
 * something to show, at most [LIMIT_MS]: without it the blank steps before (theme, lock, first screen) and Home's
 * loading state each flash by (docs/design/app-start.md, "The start window").
 *
 * Screens say when they're there with `ReportDrawnWhen`, as for any app's full-draw report: this owner is what they
 * find in `LocalFullyDrawnReporterOwner`, and it passes the report on to the activity's own, so Android's start-up
 * figures count to the same frame.
 */
internal class FirstScreen(private val activity: ComponentActivity, private val onShown: () -> Unit) : FullyDrawnReporterOwner {
    private var there = false

    // A frame later: a screen first composed while that frame is laid out still gets to say it isn't there yet.
    override val fullyDrawnReporter = FullyDrawnReporter({ activity.window.decorView.postOnAnimation(it) }, ::shown)

    /** From onCreate, once the content is set. */
    fun holdStartWindow() {
        val content = activity.findViewById<View>(android.R.id.content)
        val until = SystemClock.uptimeMillis() + LIMIT_MS
        content.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val draw = there || SystemClock.uptimeMillis() >= until
                if (draw) {
                    content.viewTreeObserver.removeOnPreDrawListener(this)
                    onShown()
                }
                return draw
            }
        })
    }

    private fun shown() {
        there = true
        with(activity.fullyDrawnReporter) {
            addReporter()
            removeReporter()
        }
    }

    internal companion object {
        /** The longest the start window stays for a first screen that isn't there: then it draws what it has. */
        const val LIMIT_MS = 1_000L
    }
}

/** Whether this process's first screen has drawn, for what starts only after it ([LaterStarts]). */
@Singleton
class FirstFrame @Inject constructor() {
    private val drawn = CompletableDeferred<Unit>()

    fun drawn() {
        drawn.complete(Unit)
    }

    /**
     * Waits for the first screen's frame, at most [LIMIT_MS]. Not at all when Android started the process in the
     * background (a scheduled task, a reminder, a widget): no screen is coming, and what waits starts at once.
     */
    suspend fun awaitIfComing() {
        if (inForeground()) withTimeoutOrNull(LIMIT_MS) { drawn.await() }
    }

    /** Android gives a process it starts for a screen the foreground's importance from the start. */
    private fun inForeground(): Boolean = runCatching {
        ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }.getOrDefault(false)

    internal companion object {
        const val LIMIT_MS = 2_000L
    }
}
