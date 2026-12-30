package dev.locus.feature.settings

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.SemanticsModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateSemantics
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.relocation.bringIntoView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.unit.toSize
import dev.locus.core.designsystem.Radius
import dev.locus.core.designsystem.Spacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The place on a page a search hit or a link leads to ([anchor], a row's [settingAnchor]). The page scrolls there and marks
 * the row for a moment, so the eye lands on it ([SettingsPageScaffold]). [onUsed] is told the moment that starts, or is given
 * up: from then on the page is the user's, also after a rotation.
 */
@Stable
internal class SettingTarget(val anchor: String, private val onUsed: () -> Unit = {}) {
    /** The row itself, while its page shows it. */
    internal var row by mutableStateOf<SettingAnchorNode?>(null)

    /** How strongly the row is marked, 0 to 1. */
    internal val mark = Animatable(0f)
    internal var markColor = Color.Unspecified

    internal var marked by mutableStateOf(false)
        private set

    /** Shown once: coming back to the page later neither scrolls nor marks. */
    private var used = false

    /**
     * Scrolls [list] until the row is on the page, then marks it. Called once the page has what it shows; a row that still
     * comes a little later is waited for, [LATE] at most. A page that goes away before that leaves the target for the next one.
     */
    suspend fun show(list: LazyListState, still: Boolean) {
        if (used) return
        val found = try {
            withTimeoutOrNull(LATE) { find(list) }
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive() // the page is gone
            null // a finger took the list
        }
        used = true
        onUsed()
        found?.let { mark(it, still) }
    }

    /** The row, once it is on the page; null when the user scrolls meanwhile. */
    private suspend fun find(list: LazyListState): SettingAnchorNode? {
        while (true) {
            val rows = list.layoutInfo.totalItemsCount
            if (lookThrough(list)) return row
            snapshotFlow { list.isScrollInProgress || row != null || list.layoutInfo.totalItemsCount != rows }.first { it }
            if (list.isScrollInProgress) return null
        }
    }

    private suspend fun mark(found: SettingAnchorNode, still: Boolean) {
        found.bringIntoView()
        marked = true
        if (still) mark.snapTo(1f) else mark.animateTo(1f)
        delay(MARKED)
        if (still) mark.snapTo(0f) else mark.animateTo(0f)
        marked = false
    }

    /** A lazy list knows nothing of rows it hasn't shown, so this goes through it a screenful at a time. */
    private suspend fun lookThrough(list: LazyListState): Boolean {
        var at = 0
        while (at < list.layoutInfo.totalItemsCount) {
            list.scrollToItem(at)
            // A lazy list also makes rows ahead of time: only one that has got its place by the next frame is in view.
            if (row != null) {
                withFrameNanos {}
                if (row?.placed == true) return true
            }
            at = maxOf(at + 1, list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: at)
        }
        list.scrollToItem(0)
        return false
    }

    private companion object {
        /** How much later than its page a row may come, in ms. Past it the page is simply open. */
        const val LATE = 5_000L

        /** Long enough to find it after the page's own motion, in ms. */
        const val MARKED = 2_000L
    }
}

/** Where a hit leads on the page being shown; null when it was opened as usual. */
@Suppress("CompositionLocalAllowlist") // Between Settings and the one row a hit leads to; a parameter would cross every page and row.
internal val LocalSettingTarget = compositionLocalOf<SettingTarget?> { null }

/** The name a row has for [SettingTarget]; tests read it to know that no row was forgotten (`SettingsIndexTest`). */
internal val SettingAnchorKey = SemanticsPropertyKey<String>("SettingAnchor", mergePolicy = { mine, _ -> mine })
internal var SemanticsPropertyReceiver.settingAnchor by SettingAnchorKey

/** Marks the row, card or heading of [setting], so a search hit can scroll to it. */
internal fun Modifier.setting(setting: Setting): Modifier = settingAnchor(setting.anchor)

/** [setting] for a row made from a list ([Setting.provider], [Setting.integration] …). */
internal fun Modifier.settingAnchor(anchor: String): Modifier = this then SettingAnchorElement(anchor)

private data class SettingAnchorElement(val anchor: String) : ModifierNodeElement<SettingAnchorNode>() {
    override fun create() = SettingAnchorNode(anchor)
    override fun update(node: SettingAnchorNode) = node.become(anchor)
    override fun InspectorInfo.inspectableProperties() {
        name = "setting"
        value = anchor
    }
}

internal class SettingAnchorNode(private var anchor: String) : Modifier.Node(), DrawModifierNode, SemanticsModifierNode, LayoutAwareModifierNode, CompositionLocalConsumerModifierNode, ObserverModifierNode {
    private var target: SettingTarget? = null

    /** On the page, not only made for it. */
    internal var placed = false
        private set

    fun become(anchor: String) {
        if (anchor == this.anchor) return
        this.anchor = anchor
        follow()
        invalidateSemantics()
    }

    override fun onAttach() = follow()

    override fun onObservedReadsChanged() = follow()

    /** The page's target, now and whenever it changes, if it is this row. */
    private fun follow() {
        leave()
        observeReads { target = currentValueOf(LocalSettingTarget)?.takeIf { it.anchor == anchor } }
        target?.row = this
    }

    private fun leave() {
        if (target?.row === this) target?.row = null
        target = null
    }

    override fun onPlaced(coordinates: LayoutCoordinates) {
        placed = true
    }

    override fun onDetach() {
        placed = false
        leave()
    }

    /** With some of the page around it, so what the row belongs to is in view too. */
    suspend fun bringIntoView() {
        val room = with(requireDensity()) { Spacing.xxl.toPx() * 2 }
        val size = requireLayoutCoordinates().size.toSize()
        bringIntoView { Rect(0f, -room, size.width, size.height + room) }
    }

    override fun ContentDrawScope.draw() {
        val target = target
        val strength = target?.mark?.value ?: 0f
        if (target != null && strength > 0f) {
            drawRoundRect(target.markColor.copy(alpha = target.markColor.alpha * strength), cornerRadius = CornerRadius(Radius.seam.toPx()))
        }
        drawContent()
    }

    override fun SemanticsPropertyReceiver.applySemantics() {
        settingAnchor = anchor
        // TalkBack says the row the search led to, not only the page's name.
        if (target?.marked == true) liveRegion = LiveRegionMode.Polite
    }
}
