package dev.locus.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.glance.ColorFilter
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.material3.ColorProviders
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import dev.locus.R
import dev.locus.core.data.widget.NeedsYouWidgetItem
import dev.locus.core.data.widget.NeedsYouWidgetModel
import dev.locus.core.designsystem.LocusDarkColors
import dev.locus.core.designsystem.LocusLightColors
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.WidgetSizes

/** The Needs you widget's palette: Locus's own, light and dark, as the other widgets. */
internal val NeedsYouWidgetColors = ColorProviders(light = LocusLightColors, dark = LocusDarkColors)

/**
 * The Needs you widget (docs/design/needs-you.md, "The widget"): a dot and the count, then the first rows that fit
 * ([WidgetLayout.needsYou]), or one line while loading, after a failed read, or with Lock Locus on. The whole widget
 * opens Needs you; a row opens its chat. Text and a vector dot only.
 */
@Composable
internal fun NeedsYouContent(context: Context, model: NeedsYouWidgetModel) {
    val colors = GlanceTheme.colors
    val res = context.resources
    val items = (model as? NeedsYouWidgetModel.Shown)?.items.orEmpty()
    val rows = WidgetLayout.needsYou(LocalSize.current.height.value, res.configuration.fontScale, items.size)
    val waiting = model is NeedsYouWidgetModel.Shown && model.count > 0
    Column(
        GlanceModifier.fillMaxSize().appWidgetBackground().cornerRadius(WidgetSizes.corner).background(colors.widgetBackground)
            .padding(WidgetSizes.padding).clickable(actionStartActivity(NeedsYouIntents.needsYou(context))),
    ) {
        Header(NeedsYouWords.header(res, model), if (waiting) colors.tertiary else colors.outline)
        NeedsYouWords.note(res, model)?.let { note ->
            Spacer(GlanceModifier.height(Spacing.xs))
            Line(note, colors.onSurfaceVariant, maxLines = 2)
        }
        items.take(rows).forEach { item ->
            Spacer(GlanceModifier.height(Spacing.sm))
            ItemRow(context, item)
        }
    }
}

@Composable
private fun Header(text: String, dot: ColorProvider) {
    Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Image(
            provider = ImageProvider(R.drawable.ic_widget_dot),
            contentDescription = null,
            colorFilter = ColorFilter.tint(dot),
            modifier = GlanceModifier.size(WidgetSizes.dot),
        )
        Spacer(GlanceModifier.width(Spacing.sm))
        Text(text, style = TextStyle(color = GlanceTheme.colors.onSurface, fontSize = WidgetSizes.statusText, fontWeight = FontWeight.Medium), maxLines = 1) // design-exception: Glance text takes a GlanceTheme colour provider (a Locus palette role), not Compose colours
    }
}

/** A row: its title (or "Locked chat") over its state; a row without a title is its state alone. */
@Composable
private fun ItemRow(context: Context, item: NeedsYouWidgetItem) {
    val colors = GlanceTheme.colors
    val res = context.resources
    val title = NeedsYouWords.title(res, item)
    Column(GlanceModifier.fillMaxWidth().clickable(actionStartActivity(NeedsYouIntents.item(context, item.chatId)))) {
        if (title != null) Line(title, colors.onSurface, maxLines = 1)
        Line(NeedsYouWords.state(res, item), colors.tertiary, maxLines = 1)
    }
}

@Composable
private fun Line(text: String, color: ColorProvider, maxLines: Int) {
    Text(text, style = TextStyle(color = color, fontSize = WidgetSizes.lineText), maxLines = maxLines) // design-exception: Glance text takes a GlanceTheme colour provider (a Locus palette role), not Compose colours
}
