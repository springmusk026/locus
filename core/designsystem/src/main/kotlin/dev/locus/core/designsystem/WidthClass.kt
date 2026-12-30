package dev.locus.core.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * Window widths and the two-pane layout for tablets, foldables and Chromebooks (docs/design/adaptive-layout.md).
 */

/** How wide the window is, by Material's breakpoints. */
enum class WidthClass { Compact, Medium, Expanded }

/** [width]'s class: under [Sizes.mediumWidth] compact, under [Sizes.contentMax] medium, wider expanded. */
fun widthClassOf(width: Dp): WidthClass = when {
    width < Sizes.mediumWidth -> WidthClass.Compact
    width < Sizes.contentMax -> WidthClass.Medium
    else -> WidthClass.Expanded
}

/** The window's [WidthClass] now; it follows a resize, a fold or a rotation. */
@Composable
fun windowWidthClass(): WidthClass {
    val width = LocalWindowInfo.current.containerSize.width
    return widthClassOf(with(LocalDensity.current) { width.toDp() })
}

/**
 * Whether a [width] × [height] window shows a list and its item side by side ([ListDetailPanes]): expanded width
 * and at least [Sizes.twoPaneMinHeight] tall. A phone in landscape (about 915 × 411dp) is wide enough but too short
 * for two columns of chrome, so it stays one screen at a time.
 */
fun twoPaneOf(width: Dp, height: Dp): Boolean = widthClassOf(width) == WidthClass.Expanded && height >= Sizes.twoPaneMinHeight

/** [twoPaneOf] for the window now. */
@Composable
fun windowTwoPane(): Boolean {
    val size = LocalWindowInfo.current.containerSize
    return with(LocalDensity.current) { twoPaneOf(size.width.toDp(), size.height.toDp()) }
}

/** Whether the window is too short for tall chrome: a phone in landscape, half of a split screen. */
@Composable
fun windowIsShort(): Boolean {
    val height = LocalWindowInfo.current.containerSize.height
    return with(LocalDensity.current) { height.toDp() } < Sizes.twoPaneMinHeight
}

/**
 * The side inset that centres a column at most [max] wide in [available]: none while it fits. A list keeps its
 * full width (it scrolls from anywhere) and puts its content in the middle.
 */
fun centringInset(available: Dp, max: Dp = Sizes.contentMax): Dp = ((available - max) / 2).coerceAtLeast(0.dp)

/**
 * True inside [ListDetailPanes]' detail pane, where the list it came from is on screen beside it: the screen
 * there shows no back arrow.
 */
@Suppress("CompositionLocalAllowlist") // Set by one layout, read by the chat's header; a parameter would cross every chat screen.
val LocalDetailPane = staticCompositionLocalOf { false }

/** One of [ListDetailPanes]' two panes. */
enum class ListDetailPane { List, Detail }

/**
 * A list and the item open from it side by side, where [windowTwoPane]: [list] at [Sizes.listPane] on the start
 * side, a hairline, then [detail] in the rest, with [LocalDetailPane] set.
 *
 * The soft keyboard lifts only the pane being typed in, the one that holds focus: the other pane's IME inset is
 * consumed, so its `imePadding` (home's ask bar, a chat's dock) stays at the bottom. With focus in neither, neither
 * is lifted. [typingIn] stands in for where focus is (screenshots, which have no keyboard); null in the app.
 */
@Composable
fun ListDetailPanes(list: @Composable () -> Unit, detail: @Composable () -> Unit, modifier: Modifier = Modifier, typingIn: ListDetailPane? = null) {
    var focused by remember { mutableStateOf<ListDetailPane?>(null) }
    val typing = typingIn ?: focused
    // Focus moving between panes may tell the one it left after the one it reached: only that pane's own loss clears it.
    val onFocus = { pane: ListDetailPane, has: Boolean -> focused = if (has) pane else focused.takeUnless { it == pane } }
    val ime = WindowInsets.ime
    Row(modifier.fillMaxSize()) {
        Box(Modifier.width(Sizes.listPane).fillMaxHeight().keyboardPane(ListDetailPane.List, typing, ime, onFocus)) { list() }
        Box(Modifier.width(Stroke.hairline).fillMaxHeight().background(Locus.colors.hairline))
        Box(Modifier.weight(1f).fillMaxHeight().keyboardPane(ListDetailPane.Detail, typing, ime, onFocus)) {
            CompositionLocalProvider(LocalDetailPane provides true) { detail() }
        }
    }
}

/** Tells [onFocus] when focus enters or leaves [pane], and keeps the keyboard's inset ([ime]) from it unless it's [typing]. */
private fun Modifier.keyboardPane(pane: ListDetailPane, typing: ListDetailPane?, ime: WindowInsets, onFocus: (ListDetailPane, Boolean) -> Unit): Modifier =
    onFocusChanged { onFocus(pane, it.hasFocus) }
        .then(if (typing == pane) Modifier else Modifier.consumeWindowInsets(ime))
