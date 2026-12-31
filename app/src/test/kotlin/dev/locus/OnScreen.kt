package dev.locus

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.robolectric.Shadows.shadowOf
import java.time.Duration

/** What is on screen in a Robolectric test, in every window (a sheet is a window of its own), and presses on it. */

internal fun settle() = repeat(3) {
    Snapshot.sendApplyNotifications()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
}

/**
 * Compose's own time in a test: its animations and waits go on only in [letPass], frame by frame, however busy the machine is.
 * Pass [recomposer] to `setContent`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ComposeTime {
    private val scheduler = TestCoroutineScheduler()
    private val frames = BroadcastFrameClock()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler) + frames + Job())
    val recomposer = Recomposer(scope.coroutineContext).also { scope.launch { it.runRecomposeAndApplyChanges() } }

    /** Lets [millis] go by, and what is due in them happen. */
    fun letPass(millis: Long) = repeat((millis / FRAME_MS).toInt().coerceAtLeast(1)) {
        Snapshot.sendApplyNotifications()
        scheduler.advanceTimeBy(FRAME_MS)
        scheduler.runCurrent()
        frames.sendFrame(scheduler.currentTime * NANOS)
        scheduler.runCurrent()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FRAME_MS))
        // Nothing is drawn here, and drawing is what moves a sliding sheet.
        windows().mapNotNull(::composeRoot).forEach { it.measureAndLayoutForTest() }
    }

    fun end() = scope.cancel()

    private companion object {
        const val FRAME_MS = 16L
        const val NANOS = 1_000_000L
    }
}

internal fun shows(text: String) = nodes().any { node -> node.labels().any { it == text } }

internal fun said() = nodes().flatMap { it.labels() }.toString()

/** Presses [label] as a screen reader does. */
internal fun tap(label: String) {
    button(label).config[SemanticsActions.OnClick].action!!.invoke()
}

/** Where [label]'s button is in its window's content. */
internal fun placeOf(label: String): Offset = button(label).boundsInRoot.center

/** A finger on the front window's content at [at], down and up again. */
internal fun touch(at: Offset) {
    val front = windows().mapNotNull(::composeRoot).last().view
    val now = SystemClock.uptimeMillis()
    listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP).forEachIndexed { i, action ->
        MotionEvent.obtain(now, now + i, action, at.x, at.y, 0).also(front::dispatchTouchEvent).recycle()
    }
}

private fun button(label: String): SemanticsNode = nodes().last { it.config.getOrNull(SemanticsActions.OnClick) != null && label in it.labels() }

private fun SemanticsNode.labels() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

private fun nodes(): List<SemanticsNode> {
    fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
    return windows().mapNotNull(::composeRoot).flatMap { all(it.semanticsOwner.rootSemanticsNode) }
}

private fun windows(): List<View> {
    val global = Class.forName("android.view.WindowManagerGlobal")

    @Suppress("UNCHECKED_CAST")
    val views = global.getDeclaredField("mViews").apply { isAccessible = true }.get(global.getMethod("getInstance").invoke(null)) as List<View>
    return views.filter { it.isAttachedToWindow }
}

private fun composeRoot(view: View): ViewRootForTest? = when (view) {
    is ViewRootForTest -> view
    is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { composeRoot(view.getChildAt(it)) }
    else -> null
}
