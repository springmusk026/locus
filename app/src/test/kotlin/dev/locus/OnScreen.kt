package dev.locus

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import org.robolectric.Shadows.shadowOf
import java.time.Duration

/** What is on screen in a Robolectric test, in every window (a sheet is a window of its own), and presses on it. */

/** Lets [millis] go by, and what is due in them happen. */
internal fun letPass(millis: Long) {
    Snapshot.sendApplyNotifications()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
}

internal fun settle() = repeat(3) { letPass(400) }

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
