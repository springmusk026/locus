package dev.locus.feature.settings

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.SemanticsModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateSemantics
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The place on a page a search hit or a link leads to ([anchor], a row's [settingAnchor]). The page scrolls there and marks
 * the row for a moment, so the eye lands on it ([SettingsPageScaffold]).
 */
@Stable
internal class SettingTarget(val anchor: String) {
    /** The row itself, while its page shows it. */
    internal var row by mutableStateOf<SettingAnchorNode?>(null)

    /** How strongly the row is marked, 0 to 1. */
    internal val mark = Animatable(0f)
    internal var markColor = Color.Unspecified

    internal var marked = false
        private set

    /** Shown once: coming back to the page later neither scrolls nor marks. */
    private var shown = false

    /**
     * Scrolls [list] until the row is on the page, then marks it. A lazy list knows nothing of rows it hasn't shown, so it
     * goes through it a screenful at a time; a page still loading gets [LOADING] to bring its rows. A finger on the list
     * wins: it ends this as any scroll.
     */
    suspend fun show(list: LazyListState, still: Boolean) {
        if (shown) return
        shown = true
        withTimeoutOrNull(LOADING) {
            while (!lookThrough(list)) {
                val rows = list.layoutInfo.totalItemsCount
                snapshotFlow { row != null || list.layoutInfo.totalItemsCount != rows }.first { it }
            }
        }
        val found = row ?: return
        found.bringIntoView()
        marked = true
        found.invalidateSemantics()
        if (still) mark.snapTo(1f) else mark.animateTo(1f)
        delay(MARKED)
        if (still) mark.snapTo(0f) else mark.animateTo(0f)
        marked = false
        found.invalidateSemantics()
    }

    private suspend fun lookThrough(list: LazyListState): Boolean {
        var at = 0
        while (row == null && at < list.layoutInfo.totalItemsCount) {
            list.scrollToItem(at)
            at = maxOf(at + 1, list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: at)
        }
        if (row == null) list.scrollToItem(0)
        return row != null
    }

    private companion object {
        /** How long a page may take to load the row, in ms. Past it the page is simply open. */
        const val LOADING = 5_000L

        /** Long enough to find it after the page's own motion, in ms. */
        const val MARKED = 2_000L
    }
}

/** Where a hit leads on the page being shown; null when it was opened as usual. */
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

internal class SettingAnchorNode(private var anchor: String) : Modifier.Node(), DrawModifierNode, SemanticsModifierNode, CompositionLocalConsumerModifierNode {
    private var target: SettingTarget? = null

    fun become(anchor: String) {
        if (anchor == this.anchor) return
        this.anchor = anchor
        onDetach()
        onAttach()
        invalidateSemantics()
    }

    override fun onAttach() {
        target = currentValueOf(LocalSettingTarget)?.takeIf { it.anchor == anchor }
        target?.row = this
    }

    override fun onDetach() {
        if (target?.row === this) target?.row = null
        target = null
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
