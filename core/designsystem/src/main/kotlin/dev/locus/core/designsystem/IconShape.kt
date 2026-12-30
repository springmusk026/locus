package dev.locus.core.designsystem

/**
 * Material's shapes Locus puts behind an icon (`MaterialShapes`, still experimental in Material 1.5:
 * https://developer.android.com/jetpack/androidx/releases/compose-material3, read 2026-12-30). A state has its own
 * ([Tone.iconShape]), so failed and done differ without their colour; the others tell groups of rows apart.
 */
enum class IconShape { Cookie4, Cookie6, Cookie9, Clover, Sunny, Burst }

/** The shape a state's icon sits in: spiky for a failure, a round cookie for a question or a result. */
fun Tone.iconShape(): IconShape = when (this) {
    Tone.Critical -> IconShape.Burst
    Tone.Caution, Tone.Live -> IconShape.Cookie9
    Tone.Neutral, Tone.Brand, Tone.Info -> IconShape.Cookie6
}
