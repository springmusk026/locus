@file:OptIn(ExperimentalMaterial3ExpressiveApi::class) // Material's shapes, the only file that may ask for them (DesignGuardTest).

package dev.locus.core.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp

/**
 * An icon in one of Material's shapes. A state's is solid ([Tone.color] with the page's colour on it); Brand and Neutral sit
 * on their quiet containers. [size]: [IconSize.hero] on a [StateSurface], [IconSize.shaped] in a row, [IconSize.tile] and
 * smaller in a [StateTile]. Decorative unless [contentDescription] says something the text beside it doesn't.
 */
@Composable
fun ShapedIcon(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    tone: Tone = Tone.Neutral,
    shape: IconShape = tone.iconShape(),
    size: Dp = IconSize.shaped,
    contentDescription: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val (fill, on) = when (tone) {
        Tone.Neutral -> colors.secondaryContainer to colors.onSecondaryContainer
        Tone.Brand -> colors.primaryContainer to colors.onPrimaryContainer
        else -> tone.color() to colors.background
    }
    IconInShape(icon, fill, on, shape, size, modifier, contentDescription)
}

/** [icon] in [on] on a [shape] of [fill]: what [ShapedIcon], [IconTile] and a [StateHeader] draw. */
@Composable
internal fun IconInShape(icon: ImageVector, fill: Color, on: Color, shape: IconShape, size: Dp, modifier: Modifier = Modifier, contentDescription: String? = null) {
    Box(modifier.size(size).background(fill, shape.toShape()), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = contentDescription, tint = on, modifier = Modifier.size(size * ICON_SHARE))
    }
}

@Composable
private fun IconShape.toShape(): Shape = when (this) {
    IconShape.Cookie4 -> MaterialShapes.Cookie4Sided
    IconShape.Cookie6 -> MaterialShapes.Cookie6Sided
    IconShape.Cookie9 -> MaterialShapes.Cookie9Sided
    IconShape.Clover -> MaterialShapes.Clover4Leaf
    IconShape.Sunny -> MaterialShapes.Sunny
    IconShape.Burst -> MaterialShapes.SoftBurst
}.toShape()

/** The icon's part of its shape: the shapes' bays need more room than a square tile's edge. */
private const val ICON_SHARE = 0.46f
