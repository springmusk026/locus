package dev.locus.widget

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import androidx.glance.GlanceTheme
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews

/** [content] as a launcher shows it: composed into RemoteViews by Glance, applied to real views, and laid out. */
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
internal suspend fun drawWidget(app: Application, width: Int = 250, height: Int = 188, content: @Composable () -> Unit): View {
    val size = DpSize(width.dp, height.dp)
    val views = GlanceRemoteViews().compose(app, size) { GlanceTheme(colors = WidgetPalette) { content() } }.remoteViews
    val parent = FrameLayout(app)
    parent.addView(views.apply(app, parent))
    val density = app.resources.displayMetrics.density
    val spec = { dp: Int -> View.MeasureSpec.makeMeasureSpec((dp * density).toInt(), View.MeasureSpec.EXACTLY) }
    parent.measure(spec(width), spec(height))
    parent.layout(0, 0, parent.measuredWidth, parent.measuredHeight)
    return parent
}

/** The texts, in order. */
internal fun View.texts(): List<String> = when (this) {
    is TextView -> listOf(text.toString())
    is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).texts() }
    else -> emptyList()
}.filter { it.isNotEmpty() }

internal fun View.find(text: String): View? = when {
    this is TextView && this.text.toString() == text -> this
    this is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).find(text) }
    else -> null
}

/** The view a tap on [view] reaches: it, or the nearest parent with a click; null when a tap does nothing. */
internal fun clickOwner(view: View): View? = generateSequence(view) { it.parent as? View }.firstOrNull { it.hasOnClickListeners() }

internal fun View.picture(): Bitmap = createBitmap(width, height).also { draw(Canvas(it)) }

/** The colour of the widget's surface: a point in the middle of its upper edge, above the content. */
internal fun View.surface(): Int = picture()[width / 2, 4]
