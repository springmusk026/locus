package dev.locus.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.IntState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.designsystem.BottomDock
import dev.locus.core.designsystem.FloatingIconButton
import dev.locus.core.designsystem.FloatingLayer
import dev.locus.core.designsystem.LocalDetailPane
import dev.locus.core.designsystem.LocusFeedbackHost
import dev.locus.core.designsystem.LocusFeedbackState
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.LocusTopBar
import dev.locus.core.designsystem.ProvideLocusFeedback
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.centringInset
import dev.locus.core.designsystem.container
import dev.locus.core.ui.largeFont
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/*
 * The frame every chat shares (docs/design/unified-agent-chats.md, "One frame"): Locus's chat and a coding agent's
 * draw their header, transcript list and dock with these, and plug their own rows, cards and composer into them,
 * so the two can't drift apart.
 */

/**
 * A chat's screen: [topBar] over the transcript ([content], given the bars' padding), [dock] at the bottom, and the
 * chat's own message host, so short messages show above the composer rather than over it. [title] is what TalkBack
 * says as the chat opens, empty until it's known; the name a chat gives itself later isn't said again.
 */
@Composable
internal fun ChatFrame(
    feedbackState: LocusFeedbackState,
    title: String,
    topBar: @Composable () -> Unit,
    dock: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (PaddingValues) -> Unit,
) {
    var opensAs by remember { mutableStateOf(title) }
    if (opensAs.isEmpty()) opensAs = title
    ProvideLocusFeedback(feedbackState) {
        LocusScreen(
            title = title,
            opensAs = opensAs,
            modifier = modifier,
            snackbarHost = { LocusFeedbackHost(feedbackState) },
            topBar = topBar,
            bottomBar = dock,
            content = content,
        )
    }
}

/**
 * A chat's header: the title, [status] under it (a project chip, where the chat runs), then [meters] and
 * [actions]. At a large font the meters move under the status line, so the title keeps the width. [below] sits
 * under the bar on its background (other chats waiting), so the transcript doesn't show through. Beside home's
 * list ([LocalDetailPane]) there is no back arrow: the list is already on screen (docs/design/adaptive-layout.md).
 */
@Composable
internal fun ChatHeader(
    title: String,
    onBack: () -> Unit,
    status: (@Composable () -> Unit)?,
    meters: (@Composable RowScope.() -> Unit)?,
    actions: @Composable RowScope.() -> Unit,
    below: @Composable () -> Unit = {},
) {
    val metersBelow = meters != null && largeFont()
    Surface(color = MaterialTheme.colorScheme.background) {
        Column {
            LocusTopBar(
                title,
                onBack = if (LocalDetailPane.current) null else onBack,
                status = if (metersBelow) {
                    {
                        Column {
                            status?.invoke()
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) { meters?.invoke(this) }
                        }
                    }
                } else {
                    status
                },
                actions = {
                    if (!metersBelow) meters?.invoke(this)
                    actions()
                },
            )
            below()
        }
    }
}

/**
 * The band under the transcript: "jump to latest" at its top edge while the user reads further up and something
 * new arrived, then the chat's [cards] (banners, questions), its [request] for an approval, then the [composer]. The cards
 * scroll within at most ~45% of the height the chat has above the keyboard (75% while something is [waiting] for an
 * answer), and within what the composer leaves, so on a small phone, in landscape, at a large font or under the reading
 * bar they can't push it off screen. A [request] keeps its answers in view itself ([dev.locus.core.ui.ApprovalFrame]): it
 * gets that height, and the cards a small share of it. [BottomDock] keeps all of it above the keyboard and the navigation bar.
 */
@Composable
internal fun ChatDockFrame(
    follower: TranscriptFollower?,
    onJumpToLatest: () -> Unit,
    waiting: Boolean,
    cards: @Composable ColumnScope.() -> Unit,
    composer: @Composable () -> Unit,
    request: (@Composable () -> Unit)? = null,
) {
    FloatingLayer {
        BottomDock {
            // As wide as the transcript at most, in the middle of a wide pane (docs/design/adaptive-layout.md).
            val room = remember { mutableIntStateOf(0) }
            Column(Modifier.widthIn(max = Sizes.contentMax).align(Alignment.CenterHorizontally).measuresRoom(room, Sizes.touchTarget * (if (largeFont()) 2 else 1) + Spacing.sm, WindowInsets.statusBars)) {
                AnimatedVisibility(
                    visible = follower != null && follower.hasUnseen && !follower.following,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg), horizontalArrangement = Arrangement.End) {
                        JumpToLatest(onClick = onJumpToLatest)
                    }
                }
                // Weighted, so the composer is measured first.
                Column(Modifier.weight(1f, fill = false).shareOf(room, if (waiting) WAITING_SHARE else CARDS_SHARE)) {
                    Column(Modifier.shareOf(room, if (request != null) BESIDE_REQUEST_SHARE else 1f).verticalScroll(rememberScrollState()), content = cards)
                    request?.invoke()
                }
                composer()
            }
        }
    }
}

/**
 * Puts the height there is to lay out in into [room]: the chat's own, whatever is above it, without its keyboard. The dock
 * stays [under] the [status] bar and the chat's header, which is taller at a large font: Back stays in reach over a long request.
 */
private fun Modifier.measuresRoom(room: MutableIntState, under: Dp, status: WindowInsets) = layout { measurable, constraints ->
    val taken = under.roundToPx() + status.getTop(this)
    val own = if (constraints.hasBoundedHeight) constraints.copy(maxHeight = (constraints.maxHeight - taken).coerceAtLeast(constraints.minHeight)) else constraints
    if (own.hasBoundedHeight) room.intValue = own.maxHeight
    val placeable = measurable.measure(own)
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/** At most [share] of [room]. */
private fun Modifier.shareOf(room: IntState, share: Float) = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(maxHeight = min(constraints.maxHeight, (room.intValue * share).roundToInt())))
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

private const val CARDS_SHARE = 0.45f
private const val WAITING_SHARE = 0.75f
private const val BESIDE_REQUEST_SHARE = 0.15f

/** Shown when the user has scrolled up and something new arrived below. */
@Composable
internal fun JumpToLatest(onClick: () -> Unit) {
    // The send arrow, pointing down.
    FloatingIconButton(LocusIcons.Send, stringResource(R.string.chat_screen_jump), onClick = onClick, rotation = 180f)
}

/** How a transcript row moves to its new place: `animateItem`'s own default. */
private val RowGlide = spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = IntOffset.VisibilityThreshold)

/**
 * The transcript list: [rows] by their stable [key], spaced as every chat's, its ends kept clear of the header
 * ([top]) and the dock ([bottom]; the dock's height already includes its fade). The row a search result or a
 * receipt link points at ([flashKey]) is washed briefly so the eye finds it. Rows that swap in for the live turn
 * in the same frame ([instant]) don't fade or glide, so nothing flashes; while a reply is written ([replying]) no row glides, or
 * they'd lag behind it. [trailing] adds items after the rows. A mouse wheel
 * over the list is the user's scroll for [follower] ([followsWheel]).
 */
@Composable
internal fun <T> ChatTranscriptList(
    list: LazyListState,
    rows: List<T>,
    key: (T) -> String,
    contentType: (T) -> Any?,
    top: Dp,
    bottom: Dp,
    modifier: Modifier = Modifier,
    flashKey: String? = null,
    instant: (T) -> Boolean = { false },
    replying: Boolean = false,
    trailing: LazyListScope.() -> Unit = {},
    follower: TranscriptFollower? = null,
    row: @Composable (T) -> Unit,
) {
    BoxWithConstraints(if (follower != null) modifier.followsWheel(follower) else modifier) {
        // The list scrolls from anywhere in a wide pane; its rows keep to a readable column in the middle.
        val side = Spacing.lg + centringInset(maxWidth)
        LazyColumn(
            state = list,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = side, end = side, top = top + Spacing.sm, bottom = bottom),
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            items(rows, key = key, contentType = contentType) { item ->
                val wash by animateColorAsState(if (key(item) == flashKey) Tone.Brand.container() else Color.Transparent, label = "search result")
                Box(
                    (if (instant(item)) Modifier.animateItem(fadeInSpec = null, placementSpec = null, fadeOutSpec = null) else Modifier.animateItem(placementSpec = if (replying) null else RowGlide))
                        .background(wash, MaterialTheme.shapes.large),
                ) { row(item) }
            }
            trailing()
        }
    }
}

/**
 * Brings a search result into view: once the transcript is [ready], scrolls to the row holding [target] (found by
 * [indexOf]) and calls [onShow] with it, or [onMiss] when no row has it.
 */
@Composable
internal fun SearchFocusEffect(
    target: String?,
    ready: Boolean,
    rowsVersion: Any?,
    list: LazyListState,
    indexOf: (String) -> Int,
    onShow: (index: Int) -> Unit,
    onMiss: (String) -> Unit,
) {
    val find by rememberUpdatedState(indexOf)
    val show by rememberUpdatedState(onShow)
    val miss by rememberUpdatedState(onMiss)
    LaunchedEffect(target, rowsVersion, ready) {
        val t = target?.takeIf { ready } ?: return@LaunchedEffect
        val index = find(t)
        if (index >= 0) {
            list.scrollToItem(index)
            show(index)
        } else {
            miss(t)
        }
    }
}

/** A washed row ([ChatTranscriptList]'s flashKey) goes back to normal after a moment. */
@Composable
internal fun FlashEffect(flashKey: String?, clear: () -> Unit) {
    val done by rememberUpdatedState(clear)
    LaunchedEffect(flashKey) {
        if (flashKey != null) {
            delay(FLASH_MS)
            done()
        }
    }
}

private const val FLASH_MS = 1_600L

/** The menu's entry to lock or unlock [chatId], where the phone has a screen lock to ask with (docs/design/app-lock.md); null otherwise. */
@Composable
internal fun rememberChatLockItem(chatId: String, chatLock: ChatLockViewModel = hiltViewModel()): ChatMenuItem? {
    val lockStatus by chatLock.status.collectAsStateWithLifecycle()
    val locker = rememberChatLocker(chatLock)
    return lockStatus?.takeIf { it.available || it.isLockedChat(chatId) }?.let { status ->
        val locked = status.isLockedChat(chatId)
        ChatMenuItem(stringResource(if (locked) R.string.chat_lock_remove else R.string.chat_lock_add), LocusIcons.Lock) { locker.toggle(chatId, !locked, false) }
    }
}

/** Other chats waiting for the user, for the banner under a chat's header (all but [chatId]). */
@Composable
internal fun rememberWaitingChats(chatId: String, waitingChats: WaitingChatsViewModel = hiltViewModel()): WaitingBannerState? {
    val entries by waitingChats.entries.collectAsStateWithLifecycle()
    return remember(entries, chatId) { waitingBanner(entries, exclude = setOf(chatId)) }
}
