package dev.locus.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.model.AppearanceSettings
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Settings → Appearance: theme, pure black, Material You colours and the chat's text size (docs/design/design-system.md). */
@HiltViewModel
class AppearanceViewModel @Inject constructor(private val settings: SettingsRepository) : ViewModel() {
    /** The process-wide appearance: already read once the app is drawn, null only before the store's first read. */
    val appearance: StateFlow<AppearanceSettings?> = settings.appearance

    fun update(transform: (AppearanceSettings) -> AppearanceSettings) = viewModelScope.launch { settings.setAppearance(transform) }
}
