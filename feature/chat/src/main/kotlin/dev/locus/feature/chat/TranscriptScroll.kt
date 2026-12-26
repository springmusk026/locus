package dev.locus.feature.chat

import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import dev.locus.core.designsystem.ChatSizes
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

/**
 * Keeps a chat transcript pinned to its newest content, the way messaging apps do:
 * - when the chat opens, it lands on the end without animating;
 * - while the user is at (or near) the bottom, growing content (new rows, streamed text, a taller
 *   last item, a smaller viewport when the keyboard or a panel opens) keeps the end in view;
 * - once the user drags away from the bottom it stops following, and [hasUnseen] turns on when
 *   something new arrives, for a "jump to latest" button;
 * - dragging (or flinging) back to the bottom resumes following.
 */
@Stable
internal class TranscriptFollower(val list: LazyListState, private val nearPx: Float) {
    /** Whether new content should keep the end in view. */
    var following by mutableStateOf(true)
        private set

    /** Something arrived below while the user was reading further up. */
    var hasUnseen by mutableStateOf(false)
        private set

    /** Counts mouse wheel and trackpad scrolls ([followsWheel]); each new one waits again for the scroll to settle. */
    internal var wheelTicks by mutableIntStateOf(0)
        private set

    internal var userScrolling by mutableStateOf(false)
    internal var landed = false

    /** How far the end of the content is below the visible area, in px (0 at the bottom). */
    fun distanceToEnd(): Float {
        val info = list.layoutInfo
        val last = info.visibleItemsInfo.lastOrNull() ?: return 0f
        if (last.index < info.totalItemsCount - 1) return Float.MAX_VALUE
        // Item offsets are relative to the start of the content area; the end of the visible content
        // area is the viewport end minus the bottom content padding.
        val visibleEnd = info.viewportEndOffset - info.afterContentPadding
        return (last.offset + last.size - visibleEnd).toFloat().coerceAtLeast(0f)
    }

    fun nearBottom(): Boolean = !list.canScrollForward || distanceToEnd() <= nearPx

    /** Snaps to the very end (no animation, so streaming doesn't fight a running animation). */
    suspend fun snapToEnd() {
        val count = list.layoutInfo.totalItemsCount
        if (count == 0) return
        val lastVisible = list.layoutInfo.visibleItemsInfo.lastOrNull()?.index
        if (lastVisible != count - 1) list.scrollToItem(count - 1)
        // The last item can be taller than the screen; scroll past its start to its end. The list only
        // consumes what is actually left to scroll.
        if (list.canScrollForward) list.scrollBy(LARGE_SCROLL)
    }

    /** "Jump to latest", or the user sent something: follow again from here. */
    suspend fun resume() {
        following = true
        hasUnseen = false
        snapToEnd()
    }

    /** A new user message (sent, or another branch shown): follow it from the end, unless the user is reading further up (#321). */
    suspend fun onUserMessage() {
        if (following || nearBottom()) resume() else hasUnseen = true
    }

    /** Opened at, or asked for, somewhere other than the end: stay put until the user scrolls back down. */
    internal fun holdHere() {
        following = false
        landed = true
    }

    internal fun wheeled() {
        userScrolling = true
        wheelTicks++
    }

    /**
     * Brought back from saved state, until the transcript is ready again and a frame has passed: what it already
     * showed (its rows, its last message, the live turn) isn't news, so it neither offers "jump to latest" for it
     * nor follows it down.
     */
    internal var restored = false

    /**
     * What the transcript held when it was last seen: its `contentVersion`'s hash (rows, the live turn), kept with the
     * saved state. Coming back from another screen, a reply that finished meanwhile differs from it, and that is news.
     */
    internal var seenContent = 0

    internal fun onUserScrollSettled() {
        following = nearBottom()
        if (following) hasUnseen = false
    }

    internal fun onNewContent() {
        if (landed && !following) hasUnseen = true
    }

    internal companion object {
        const val LARGE_SCROLL = 1_000_000f

        /**
         * Kept through a rotation, a fold, a window resize and process death: whether it had landed, whether it
         * follows, and whether something new is waiting below. Without it the recreated screen lands on the end
         * again, and the reader loses their place; the list's own state keeps the position. After process death the
         * rows load later: until they have ([restored]), nothing counts as new or sent, except content that differs
         * from what was last seen ([seenContent]).
         */
        fun saver(list: LazyListState, nearPx: Float): Saver<TranscriptFollower, List<Any>> = Saver(
            save = { listOf(listOf(it.landed, it.following, it.hasUnseen), it.seenContent) },
            restore = { (flags, seen) ->
                @Suppress("UNCHECKED_CAST")
                val (landed, following, unseen) = flags as List<Boolean>
                TranscriptFollower(list, nearPx).apply {
                    this.landed = landed
                    this.following = following
                    hasUnseen = unseen
                    seenContent = seen as Int
                    restored = true
                }
            },
        )
    }
}

/** What's new in the transcript, for [follower]; nothing is while it's [TranscriptFollower.restored]. */
@Composable
private fun NewsEffects(follower: TranscriptFollower, lastUserKey: String?, contentVersion: Any, streamLength: () -> Int) {
    // The user just sent something: bring them down to it when they were at the end. Sent (a steer) or a branch
    // shown while they read further up, their place stays and "jump to latest" offers the way down (#321).
    LaunchedEffect(follower, lastUserKey) {
        if (follower.landed && !follower.restored) follower.onUserMessage()
    }
    // Something new arrived: if they're reading further up, offer "jump to latest" instead of yanking them.
    LaunchedEffect(follower, contentVersion) {
        if (follower.restored) return@LaunchedEffect
        follower.seenContent = contentVersion.hashCode()
        follower.onNewContent()
    }
    LaunchedEffect(follower) { snapshotFlow(streamLength).collect { if (!follower.restored) follower.onNewContent() } }
}

/**
 * Restored: once the transcript is back (at once after a rotation, when its rows load after process death) and the
 * effects that read news have seen it as it was, a frame later, changes are news again. After those effects, so they
 * see [TranscriptFollower.restored] first. Content that differs from what was last seen (a reply that finished while
 * the chat was behind another screen) is news then.
 */
@Composable
private fun EndRestore(follower: TranscriptFollower, ready: Boolean, contentVersion: Any) {
    val content by rememberUpdatedState(contentVersion)
    LaunchedEffect(follower, ready) {
        if (!ready || !follower.restored) return@LaunchedEffect
        withFrameNanos { }
        follower.restored = false
        val now = content.hashCode()
        if (now != follower.seenContent) {
            follower.seenContent = now
            follower.onNewContent()
        }
    }
}

/** A wheel's scroll may run as one step that never shows as in progress: [follower] settles once it has stopped. */
@Composable
private fun SettleAfterWheel(follower: TranscriptFollower, list: LazyListState) {
    LaunchedEffect(follower) {
        snapshotFlow { follower.wheelTicks }.collectLatest { ticks ->
            if (ticks == 0) return@collectLatest
            delay(WHEEL_SETTLE_MS)
            snapshotFlow { list.isScrollInProgress }.first { !it }
            if (follower.userScrolling) {
                follower.userScrolling = false
                follower.onUserScrollSettled()
            }
        }
    }
}

/**
 * A mouse wheel or a trackpad scrolling the transcript up or down is the user's own scroll, as a drag is: no drag
 * starts, so without this the list, still following, would pull back to the end under the wheel. On the transcript
 * list itself ([ChatTranscriptList]), so a wheel over the composer, the dock's cards or a live panel isn't one; and
 * only a vertical one, so a sideways scroll of a code block or a table isn't either. The [follower] settles once
 * the wheel's scroll has stopped.
 */
internal fun Modifier.followsWheel(follower: TranscriptFollower): Modifier = pointerInput(follower) {
    awaitPointerEventScope {
        while (true) {
            // Seen before the list scrolls with it, so following stops before the list moves.
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.type == PointerEventType.Scroll && event.changes.any { it.scrollDelta.y != 0f }) follower.wheeled()
        }
    }
}

/**
 * Remembers a [TranscriptFollower] and runs its effects.
 * [ready] is true once the transcript has loaded; [contentVersion] changes whenever rows are added;
 * [streamLength] is read in a snapshot flow (not in composition) to notice the live turn growing; [lastUserKey] is the newest user message, so sending one brings the user down.
 */
@Composable
internal fun rememberTranscriptFollower(
    list: LazyListState,
    ready: Boolean,
    contentVersion: Any,
    streamLength: () -> Int,
    lastUserKey: String?,
    /** Opening at a particular message (from search): don't snap to the end, and don't follow. */
    holdPosition: Boolean = false,
): TranscriptFollower {
    val nearPx = with(LocalDensity.current) { ChatSizes.followSlack.toPx() }
    val follower = rememberSaveable(list, saver = TranscriptFollower.saver(list, nearPx)) { TranscriptFollower(list, nearPx) }

    // Open on the newest message, once, without animating. A second snap after a frame catches rows
    // whose height settled after the first layout (images, code blocks).
    LaunchedEffect(follower, ready) {
        if (!ready || follower.landed) return@LaunchedEffect
        if (holdPosition) {
            follower.holdHere()
            return@LaunchedEffect
        }
        follower.snapToEnd()
        withFrameNanos { }
        follower.snapToEnd()
        follower.landed = true
    }

    // Only the user's own drags decide whether we stop or resume following.
    LaunchedEffect(follower) {
        list.interactionSource.interactions.collect { if (it is DragInteraction.Start) follower.userScrolling = true }
    }
    SettleAfterWheel(follower, list)
    LaunchedEffect(follower) {
        snapshotFlow { list.isScrollInProgress }.collect { scrolling ->
            if (!scrolling && follower.userScrolling) {
                follower.userScrolling = false
                follower.onUserScrollSettled()
            }
        }
    }

    NewsEffects(follower, lastUserKey, contentVersion, streamLength)
    EndRestore(follower, ready, contentVersion)

    // Keep the end in view whenever it moves away while following (content grew or the viewport shrank).
    LaunchedEffect(follower) {
        snapshotFlow { follower.distanceToEnd() }.collectLatest { distance ->
            if (follower.landed && follower.following && !follower.userScrolling && distance > 0f) {
                follower.snapToEnd()
            }
        }
    }
    return follower
}

/** How long after a mouse wheel's last notch its scroll counts as settled (if nothing still scrolls then). */
private const val WHEEL_SETTLE_MS = 150L
