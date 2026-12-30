package dev.locus.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.layout.Column
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.text.FontWeight
import dev.locus.core.data.widget.NeedsYouKind
import dev.locus.core.data.widget.NeedsYouWidgetItem
import dev.locus.core.data.widget.NeedsYouWidgetModel
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.WidgetSizes

/**
 * The Needs you widget (docs/design/needs-you.md, "The widget"): the count, then the first rows that fit
 * ([WidgetLayout.needsYou]), or one line while loading, after a failed read, or with Lock Locus on. The whole widget is
 * amber while something waits for an answer, and only then: results to read are counted on the neutral surface. It opens
 * Needs you; a row opens its chat.
 */
@Composable
internal fun NeedsYouContent(context: Context, model: NeedsYouWidgetModel) {
    val res = context.resources
    val size = LocalSize.current
    val shown = model as? NeedsYouWidgetModel.Shown
    val items = shown?.items.orEmpty()
    val state = if (shown != null && shown.asks > 0) WidgetState.WAITING else WidgetState.NEUTRAL
    val title = NeedsYouWords.header(res, model)
    val lines = linesOf(context, title, WidgetSizes.titleText, titleWidth(size.width.value))
    val note = NeedsYouWords.note(res, model)
    val plan = WidgetLayout.needsYou(size.height.value, textScale(context), items.size, lines, note != null)
    WidgetSurface(state, GlanceModifier.clickable(actionStartActivity(NeedsYouIntents.needsYou(context)))) {
        WidgetTitle(title, state, plan.titleLines, plan.smallTitle)
        note?.takeIf { plan.note > 0 }?.let {
            Spacer(GlanceModifier.height(Spacing.xs))
            WidgetText(it, GlanceTheme.colors.onSurfaceVariant, maxLines = plan.note)
        }
        items.take(plan.rows).forEach { ItemRow(context, it, state) }
    }
}

/** A row: its title (or "Locked chat") over its state; a row without a title is its state alone. */
@Composable
private fun ItemRow(context: Context, item: NeedsYouWidgetItem, state: WidgetState) {
    val colors = GlanceTheme.colors
    val res = context.resources
    val title = NeedsYouWords.title(res, item)
    Column(
        GlanceModifier.fillMaxWidth().clickable(actionStartActivity(NeedsYouIntents.item(context, item.chatId))).padding(vertical = Spacing.xs),
    ) {
        if (title != null) WidgetText(title, colors.onSurface, WidgetSizes.rowText, weight = FontWeight.Medium)
        // A result among them doesn't ask for anything, so it isn't in amber's words.
        WidgetText(NeedsYouWords.state(res, item), if (item.kind == NeedsYouKind.RESULT) colors.onSurfaceVariant else state.words())
    }
}
