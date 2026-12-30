package dev.locus.core.designsystem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy

/**
 * The one sheet, used instead of dialogs for forms, pickers and confirmations: a title, an
 * optional primary action in the header, and scrolling content that stays above the keyboard.
 *
 * Show it with [SheetFor] or [SheetWhen], never under a bare `if`: they keep it on screen until it has slid away.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocusSheet(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    action: String? = null,
    actionEnabled: Boolean = true,
    actionTone: Tone = Tone.Brand,
    onAction: (() -> Unit)? = null,
    /** False when the content is its own lazy list (long content), which must not sit in a scrolling column. */
    scrollable: Boolean = true,
    /**
     * False while the sheet must stay open (work in progress with its own Cancel): Back, a swipe and a tap
     * outside then leave it where it is. Never hide a sheet without closing it: a hidden sheet's window
     * still covers the screen and takes every tap.
     */
    dismissible: Boolean = true,
    /**
     * The form holds something typed that isn't saved (#554): Back, a swipe or a tap outside first asks whether to
     * discard it ([DiscardChangesSheet]), instead of closing at once. The sheet's own buttons aren't affected.
     */
    unsavedChanges: Boolean = false,
    /** Why the [action] (or a removal) didn't work: under the header, above the scrolling content, so it is seen wherever the content is. */
    problem: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val closing = rememberSheetClosing(dismissible, unsavedChanges)
    val body: @Composable (SheetState) -> Unit = { state ->
        SheetBody(
            handle = { SheetHandle(state, closing) },
            // The action sits beside the title while the title keeps most of the width, and under it
            // otherwise (a long label, a large font), so the title is never squeezed to a column.
            header = {
                SheetHeader(title, subtitle) {
                    if (action != null && onAction != null) SheetAction(action, onAction, actionEnabled, actionTone)
                }
            },
            problem = problem,
            scrollable = scrollable,
            content = content,
        )
    }
    val place = rememberSheetPlace(closing, onDismiss)
    if (place != null) {
        // A page of [SheetPages]: its window is open already, so this is what's in it. The window keeps its own
        // name for TalkBack, so the page says which one came in.
        Column(modifier.fillMaxWidth().semantics { paneTitle = title }) { body(place) }
    } else {
        SheetWindow(closing, onDismiss, modifier, body)
    }
    // After the form, so its window opens on top, after a rotation too.
    CompositionLocalProvider(LocalSheetPage provides null) {
        SheetWhen(closing.asking.value) {
            DiscardChangesSheet(onDiscard = { closing.asking.value = false; onDismiss() }, onKeepEditing = { closing.asking.value = false })
        }
    }
}

/** Material's sheet with Locus's look, in a window of its own, and its way out when the [SheetFor] around it closes. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SheetWindow(closing: SheetClosing, onDismiss: () -> Unit, modifier: Modifier = Modifier, content: @Composable (SheetState) -> Unit) {
    // The sheet is a window of its own: a secret field in it ([SecretContent]) makes this window secure.
    val secrets = remember { SecureWindow() }
    val track = remember { SheetTrack() }
    val mayChangeTo = remember(closing, track) { { value: SheetValue -> closing.mayChangeTo(value, track.held) } }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = mayChangeTo)
    SheetUpkeep(sheetState, closing, track, onDismiss)
    val leaving = sheetLeaves(sheetState)
    closing.leaving = leaving
    SheetMotion {
        ModalBottomSheet(
            // [SheetUpkeep] says so instead.
            onDismissRequest = {},
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(topStart = Radius.sheet, topEnd = Radius.sheet),
            // Ours, at the top of the content (SheetHandle): Material wraps whatever it is given in two nodes of its own.
            dragHandle = null,
            // The sheet stays below the status bar by a fixed inset, not Material's, which pads the content by as
            // much of the status bar as the sheet's top covers: a nearly full-height sheet then changed height as it
            // moved, its open position with it, and bounced in a loop after a fling (#600).
            modifier = modifier.onSizeChanged { track.height = it.height }.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
            contentWindowInsets = { WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom) },
            // The sheet's window has system bar icons of its own: in Locus's theme, not the phone's (Settings → Appearance).
            properties = ModalBottomSheetProperties(
                isAppearanceLightStatusBars = !Locus.isDark,
                isAppearanceLightNavigationBars = !Locus.isDark,
                securePolicy = if (secrets.secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
            ),
        ) {
            val sheetView = LocalView.current
            val secure = secrets.secure
            LaunchedEffect(secure) { markSensitive(sheetView, secure) }
            if (leaving) LetGoOfWindow(sheetView)
            CompositionLocalProvider(LocalSecureWindow provides secrets) {
                // The touch is noted here, not on the sheet: Material moves only what's in it, and its touch area stays behind.
                Column(Modifier.fillMaxWidth().then(track.touches()).then(if (leaving) Modifier.inert() else Modifier).imePadding()) { content(sheetState) }
            }
        }
    }
}

/** What's in the sheet: the handle, the header, the [problem] and the content, which scrolls between them and the keyboard. */
@Composable
private fun SheetBody(
    handle: @Composable () -> Unit,
    header: @Composable () -> Unit,
    problem: String?,
    scrollable: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        handle()
        header()
        if (problem != null) SheetProblem(problem)
        // A sheet opened from this one is a window on top of it, never a page in its place.
        CompositionLocalProvider(LocalSectionInset provides 0.dp, LocalSheetPage provides null) {
            Column(
                Modifier.fillMaxWidth().weight(1f, fill = false).then(if (scrollable) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                    .padding(start = Spacing.xl, end = Spacing.xl, top = Spacing.sm, bottom = if (scrollable) Spacing.xxl else 0.dp),
                verticalArrangement = Arrangement.spacedBy(Spacing.md),
                content = content,
            )
        }
    }
}

@Composable
private fun SheetAction(label: String, onClick: () -> Unit, enabled: Boolean, tone: Tone) {
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = if (tone == Tone.Critical) {
            ButtonDefaults.buttonColors(containerColor = Locus.colors.critical, contentColor = MaterialTheme.colorScheme.surface)
        } else {
            ButtonDefaults.buttonColors()
        },
    ) { Text(label) }
}

/** One for the sheet's life: Material keys the sheet's saved state on `confirmValueChange`, and a new one starts hidden and slides the sheet in again. */
@Composable
private fun rememberSheetClosing(dismissible: Boolean, unsavedChanges: Boolean): FormClosing {
    val dismissibleNow = rememberUpdatedState(dismissible)
    val unsavedNow = rememberUpdatedState(unsavedChanges)
    val asking = rememberSaveable { mutableStateOf(false) }
    return remember { FormClosing(dismissibleNow, unsavedNow, asking) }
}

/** Whether a sheet may close by Back, a swipe or a tap outside, and what that does. */
internal interface SheetClosing {
    /** The caller has closed it ([SheetFor]) and it is sliding away: that needs no asking, and nothing brings it back. */
    var leaving: Boolean

    /** Whether Back, a swipe or the handle may close the sheet now (perhaps after asking). */
    val mayClose: Boolean

    fun request(onDismiss: () -> Unit)

    /** What is in the sheet now: in [SheetPages], closing one page can lead to another. */
    val page: Any get() = this

    /** Material's `confirmValueChange`. It asks with every step of a drag past the middle too, while the sheet is still [held]. */
    @OptIn(ExperimentalMaterial3Api::class)
    fun mayChangeTo(value: SheetValue, held: Boolean = false): Boolean
}

/**
 * How a [LocusSheet] closes: not at all while it isn't [dismissible], after "Discard your changes?" ([asking])
 * while it holds [unsaved] text, at once otherwise.
 */
internal class FormClosing(
    private val dismissible: State<Boolean>,
    private val unsaved: State<Boolean>,
    val asking: MutableState<Boolean>,
) : SheetClosing {
    override var leaving: Boolean = false

    override val mayClose: Boolean get() = dismissible.value

    override fun request(onDismiss: () -> Unit) {
        when {
            leaving || !dismissible.value -> Unit
            unsaved.value -> asking.value = true
            else -> onDismiss()
        }
    }

    /** Hiding is refused while the question decides, which waits for the finger to let go: the sheet can still be pulled back. */
    @OptIn(ExperimentalMaterial3Api::class)
    override fun mayChangeTo(value: SheetValue, held: Boolean): Boolean = when {
        leaving -> value == SheetValue.Hidden
        value != SheetValue.Hidden -> true
        !dismissible.value -> false
        unsaved.value -> {
            asking.value = asking.value || !held
            false
        }
        else -> true
    }
}

/** [LocusSheet]'s problem line, read out when it appears; a long one (a server's own words) scrolls instead of taking the form's room. */
@Composable
private fun SheetProblem(text: String) {
    Text(
        text,
        Modifier.fillMaxWidth().padding(start = Spacing.xl, end = Spacing.xl, bottom = Spacing.sm)
            .heightIn(max = Sizes.sheetProblem * LocalDensity.current.fontScale).verticalScroll(rememberScrollState())
            .semantics { liveRegion = LiveRegionMode.Polite },
        color = Locus.colors.onCriticalContainer,
        style = LocusType.supporting,
    )
}

/** A sheet's title and subtitle, with its [action] beside them while the title keeps most of the width, under them otherwise. */
@Composable
private fun SheetHeader(title: String, subtitle: String?, action: @Composable () -> Unit) {
    SideOrBelow(
        Modifier.fillMaxWidth().padding(start = Spacing.xl, end = Spacing.lg, bottom = Spacing.sm),
        gap = Spacing.sm,
        // A subtitle of more than two short lines keeps the full width: the action goes under it.
        // So does a large font (from 150%), where a short subtitle beside the action was squeezed to a word a line.
        mainShare = if (isLargeFont() || (subtitle?.length ?: 0) > SHEET_SUBTITLE_BESIDE_CHARS) 1f else 0.6f,
        main = {
            Column {
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge.directedBy(title), maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyMedium.directedBy(subtitle), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        side = action,
    )
}

/** A sheet subtitle longer than this (about two lines beside an action) puts the action under it. */
private const val SHEET_SUBTITLE_BESIDE_CHARS = 80
