package dev.locus.core.designsystem

import android.view.View
import android.view.WindowManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

// How a sheet comes and goes. A sheet is a window of its own, and Material only slides it out when it is asked to
// hide: one whose caller just stops composing it is gone in a single frame, with its scrim. These hosts keep it
// composed until it has slid away, whatever closed it (a button, a pick, Back, a swipe, a tap outside).

/**
 * The sheet about [value], from the moment [value] is set until its [LocusSheet] (or [ConfirmSheet], or any sheet
 * built on them) has slid away after [value] became null. Closing is still only a matter of setting the state to null:
 * what a button does besides happens at once, not when the sheet has gone.
 *
 * While it leaves, the sheet still shows the last value and takes no tap or key, so nothing in it can be pressed
 * twice. [content] must take what goes away with the sheet from its parameter, not from the state behind it: that
 * state is already empty while the sheet leaves. A value set again meanwhile is a new sheet, with nothing left over
 * from the one before.
 */
@Composable
fun <T : Any> SheetFor(value: T?, content: @Composable (T) -> Unit) {
    // A sheet that hasn't opened costs one remembered flag: every reply in a chat has a few of these.
    val opened = remember { booleanArrayOf(false) }
    if (value == null && !opened[0]) return
    opened[0] = true
    val held = rememberSaveable(saver = HeldSheet.saver<T>()) { HeldSheet() }
    held.follow(value)
    val shown = value ?: held.last ?: return
    val outer = LocalSheetExit.current
    // Each opening is a sheet of its own: what was typed or scrolled in the last one isn't in this one.
    key(held.opening) {
        val exit = remember { SheetExit(outer) }
        SideEffect {
            exit.asked = value == null
            if (value != null) held.last = value
        }
        CompositionLocalProvider(LocalSheetExit provides exit) { content(shown) }
        if (value == null) {
            LaunchedEffect(Unit) {
                snapshotFlow { exit.sheets.isEmpty() }.first { it }
                held.last = null
            }
        }
    }
}

/** [SheetFor] for a sheet that is simply [open] or not. */
@Composable
fun SheetWhen(open: Boolean, content: @Composable () -> Unit) {
    SheetFor(if (open) Unit else null) { content() }
}

/**
 * Sheets that lead to one another (the + sheet to Mode, a step to the next) in one sheet: when [value] changes to
 * another [page], what's in the sheet crossfades and its height follows, instead of one sheet dropping and the next
 * sliding up. Opens and leaves as [SheetFor] does.
 *
 * Every value must show a [LocusSheet], or one built on it: [content] has nothing else to appear in. By default each
 * enum entry, text and class of a sealed type is a page, so a step whose progress changes stays the page it is.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("ModifierMissing") // Opens a window; there is nothing to place in the caller's layout.
@Composable
fun <T : Any> SheetPages(value: T?, page: (T) -> Any = ::sheetPageOf, content: @Composable (T) -> Unit) {
    SheetFor(value) { shown ->
        val closing = remember { PagesClosing() }
        SheetWindow(closing, onDismiss = {}) { sheet ->
            AnimatedContent(
                shown,
                transitionSpec = { fadeIn(Motion.quick()) togetherWith fadeOut(Motion.quick()) using SizeTransform(clip = false) { _, _ -> Motion.quick() } },
                contentKey = page,
            ) { current ->
                val place = remember(sheet) { SheetPage(sheet) }
                val here = transition.targetState == EnterExitState.Visible
                SideEffect { if (here) closing.place = place }
                Box(if (here) Modifier else Modifier.inert()) {
                    CompositionLocalProvider(LocalSheetPage provides place) { content(current) }
                }
            }
        }
    }
}

/** A name rather than the class itself, so what's saved under it is found again after the process died. */
private fun sheetPageOf(value: Any): Any = if (value is Enum<*> || value is String) value else value.javaClass.name

/** What a [SheetFor] remembers: the [last] value, and how often it opened ([opening], kept with what's saved in the sheet). */
@Stable
private class HeldSheet<T : Any>(var opening: Int = 0, private var open: Boolean = false) {
    var last by mutableStateOf<T?>(null)

    fun follow(value: T?) {
        if (value != null && !open) opening++
        open = value != null
    }

    companion object {
        fun <T : Any> saver() = Saver<HeldSheet<T>, List<Int>>(
            save = { listOf(it.opening, if (it.open) 1 else 0) },
            restore = { (opening, open) -> HeldSheet(opening, open == 1) },
        )
    }
}

/** What a [SheetFor] and the sheets in it tell each other: that they should leave, and which are still on screen. */
@Stable
internal class SheetExit(private val outer: SheetExit?) {
    var asked by mutableStateOf(false)
    val sheets = mutableStateListOf<Any>()

    /** A sheet opened from another leaves with it. */
    val leaving: Boolean get() = asked || outer?.leaving == true

    fun showing(sheet: Any) {
        sheets += sheet
        outer?.showing(sheet)
    }

    fun gone(sheet: Any) {
        sheets -= sheet
        outer?.gone(sheet)
    }
}

@Suppress("CompositionLocalAllowlist") // Between a host and the sheet in it, however the caller nests them.
private val LocalSheetExit = staticCompositionLocalOf<SheetExit?> { null }

/** Whether the [SheetFor] around this sheet has closed: hides [state] and says when it has gone. False outside a host. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun sheetLeaves(state: SheetState): Boolean {
    val exit = LocalSheetExit.current ?: return false
    DisposableEffect(exit, state) {
        exit.showing(state)
        onDispose { exit.gone(state) }
    }
    val leaving = exit.leaving
    if (leaving) {
        LaunchedEffect(exit, state) {
            try {
                if (state.isVisible || state.targetValue != SheetValue.Hidden) state.hide()
            } catch (_: CancellationException) {
                // A drag or another animation took the sheet over: then it is simply gone, never stuck on screen.
                currentCoroutineContext().ensureActive()
            }
            exit.gone(state)
        }
    }
    return leaving
}

/**
 * Gives the keyboard and Back to the screen underneath as soon as the sheet leaves, as if it were gone: a field the
 * pick focuses gets its keyboard at once.
 */
@Composable
internal fun LetGoOfWindow(sheetView: View) {
    LaunchedEffect(sheetView) {
        (sheetView.parent as? DialogWindowProvider)?.window?.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
    }
}

/** Drawn, but neither tappable nor read out: for a sheet on its way out. */
internal fun Modifier.inert(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}.clearAndSetSemantics {}

/** The window of [SheetPages] closes the way the [page] in it does. */
internal class PagesClosing : SheetClosing {
    var place: SheetPage? by mutableStateOf(null)

    override val page: Any get() = place ?: this

    override var leaving: Boolean = false

    override val mayClose: Boolean get() = place?.closing?.mayClose ?: true

    /** The page's own onDismiss, not the window's, which has none. */
    override fun request(onDismiss: () -> Unit) {
        val here = place ?: return
        if (!leaving) here.closing?.request(here.onDismiss)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun mayChangeTo(value: SheetValue, held: Boolean): Boolean =
        if (leaving) value == SheetValue.Hidden else place?.closing?.mayChangeTo(value, held) ?: true
}

/** A page's place in the window of [SheetPages]: taken by the first [LocusSheet] in the page; a second one opens on top. */
@OptIn(ExperimentalMaterial3Api::class)
@Stable
internal class SheetPage(val sheet: SheetState) {
    /** How the sheet in this place closes; null until one took it. */
    var closing: SheetClosing? = null
        private set
    var onDismiss: () -> Unit = {}

    private var turns by mutableIntStateOf(0)

    fun take(by: SheetClosing): Boolean {
        turns // read, so a sheet that found the place taken looks again when it's free
        if (closing == null) closing = by
        return closing === by
    }

    fun leave(by: SheetClosing) {
        if (closing === by) {
            closing = null
            turns++
        }
    }
}

@Suppress("CompositionLocalAllowlist") // Between SheetPages and the sheet in it, as LocalSheetExit.
internal val LocalSheetPage = staticCompositionLocalOf<SheetPage?> { null }

/** The sheet this [LocusSheet] is a page of ([SheetPages]), or null when it opens a window of its own. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun rememberSheetPlace(closing: SheetClosing, onDismiss: () -> Unit): SheetState? {
    val place = LocalSheetPage.current?.takeIf { it.take(closing) } ?: return null
    DisposableEffect(place, closing) { onDispose { place.leave(closing) } }
    SideEffect { place.onDismiss = onDismiss }
    return place.sheet
}
