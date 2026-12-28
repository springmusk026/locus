package dev.locus.core.model

import kotlinx.serialization.Serializable

/**
 * Settings → Appearance (docs/design/design-system.md, "Appearance"): light or dark, pure black, Material You
 * colours and the chat transcript's text size. On the phone only. Not sealed: it grants the agent nothing,
 * and a change made outside Locus only changes how Locus looks and which screen it starts on.
 */
@Serializable
data class AppearanceSettings(
    val theme: ThemeMode = ThemeMode.SYSTEM,
    /** In the dark theme, the background and surfaces are black (#000000) and cards a few steps above it. */
    val pureBlack: Boolean = false,
    /** Material You: the neutrals and the accent come from the wallpaper (Android 12 and later). */
    val dynamicColor: Boolean = false,
    /** The size of messages in the chat transcript, on top of the phone's own font size. */
    val transcriptText: TranscriptTextSize = TranscriptTextSize.DEFAULT,
    /** Locus opened from its icon starts in the chat that was open last, instead of on home (docs/design/app-start.md). */
    val startInLastChat: Boolean = false,
)

/** Whether Locus is light or dark. [SYSTEM] follows the phone. */
@Serializable
enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK,
    ;

    /** Whether Locus is dark in this mode while the phone is dark ([systemDark]) or light. */
    fun isDark(systemDark: Boolean): Boolean = when (this) {
        SYSTEM -> systemDark
        LIGHT -> false
        DARK -> true
    }
}

/** The transcript's text size, as a factor on the default size ([DEFAULT] is 1, today's size). */
@Serializable
enum class TranscriptTextSize(val scale: Float) {
    SMALL(scale = 0.9f),
    DEFAULT(scale = 1f),
    LARGE(scale = 1.15f),
    LARGER(scale = 1.3f),
}
