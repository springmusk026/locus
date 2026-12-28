package dev.locus

import android.content.Context
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.di.IoDispatcher
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.model.AppearanceSettings
import dev.locus.core.model.ThemeMode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A copy of the theme choice alone (light or dark, pure black, Material You), so a start's first frame is already in it:
 * the settings themselves are checked against their seals first, which can take longer than that frame
 * (docs/design/app-start.md, "The theme"). The copy isn't sealed, so it is only ever drawn with, never written back to
 * the settings and never used to decide anything; the settings replace it as soon as they are read.
 */
@Singleton
class StartTheme @Inject constructor(
    @ApplicationContext context: Context,
    private val settings: SettingsRepository,
    @param:ApplicationScope private val scope: CoroutineScope,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) {
    // Android reads the file on a thread of its own from here on, so [copy] finds it in memory.
    private val prefs = context.getSharedPreferences("start_theme", Context.MODE_PRIVATE)

    /** The theme as last seen; null before the first copy. */
    fun copy(): AppearanceSettings? {
        val theme = runCatching { prefs.getString(THEME, null) }.getOrNull()?.let { name -> ThemeMode.entries.firstOrNull { it.name == name } } ?: return null
        return AppearanceSettings(theme = theme, pureBlack = flag(PURE_BLACK), dynamicColor = flag(DYNAMIC))
    }

    private fun flag(key: String): Boolean = runCatching { prefs.getBoolean(key, false) }.getOrDefault(false)

    /** Reads the settings' appearance now, and keeps the copy as it changes. */
    fun start() {
        val appearance = settings.appearance
        scope.launch(io) {
            appearance.filterNotNull().collect { now ->
                if (AppearanceSettings(now.theme, now.pureBlack, now.dynamicColor) != copy()) {
                    prefs.edit {
                        putString(THEME, now.theme.name)
                        putBoolean(PURE_BLACK, now.pureBlack)
                        putBoolean(DYNAMIC, now.dynamicColor)
                    }
                }
            }
        }
    }

    private companion object {
        const val THEME = "theme"
        const val PURE_BLACK = "pure_black"
        const val DYNAMIC = "dynamic_color"
    }
}
