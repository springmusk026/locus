package dev.locus.widget

import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.glance.GlanceId
import androidx.glance.GlanceTheme
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.provideContent
import dagger.hilt.android.EntryPointAccessors
import dev.locus.core.data.widget.NeedsYouWidgetModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The Needs you widget (docs/design/needs-you.md, "The widget"): how many things need the user, as home counts
 * them, or how many results are there to read, and the first few (an approval, a question, a proposal, a result). A locked chat's row is never named;
 * with Lock Locus on only the count shows. It only opens Locus: nothing is approved or answered from the home screen.
 * No periodic updates: [LocusWidgetUpdater] pushes it when what it shows changes, while one is placed.
 */
class LocusNeedsYouWidget : GlanceAppWidget() {
    // Composed for each size the launcher reports, so a taller widget shows more rows ([WidgetLayout.needsYou]).
    override val sizeMode: SizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val feed = EntryPointAccessors.fromApplication(context, WidgetEntryPoint::class.java).needsYouWidgetFeed()
        // Wait a little for the feed and the lock's settings, so a placed widget doesn't flash "Loading…"; past that, it says so.
        val initial = withTimeoutOrNull(FIRST_STATE_MS) { feed.state.first { it != NeedsYouWidgetModel.Loading } } ?: NeedsYouWidgetModel.Loading
        provideContent {
            val model by feed.state.collectAsState(initial)
            GlanceTheme(colors = WidgetPalette) { NeedsYouContent(context, model) }
        }
    }

    private companion object {
        const val FIRST_STATE_MS = 5_000L
    }
}

/**
 * Android starts this by name from the manifest (app/r8-kept-names.txt). Placing the first Needs you widget or
 * removing the last one turns the updater's work for it on or off, so the feed isn't watched for a widget that
 * isn't there.
 */
class LocusNeedsYouWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = LocusNeedsYouWidget()

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        EntryPointAccessors.fromApplication(context, WidgetEntryPoint::class.java).widgetUpdater().needsYouPlaced(true)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        EntryPointAccessors.fromApplication(context, WidgetEntryPoint::class.java).widgetUpdater().needsYouPlaced(false)
    }
}
