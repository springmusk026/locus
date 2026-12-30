package dev.locus.feature.settings

import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ThemeMode

/** What the hub does besides opening a page. */
internal class HubActions(
    /** Opens what a search found, at its place. */
    val onFound: (SettingEntry) -> Unit = {},
    val onTheme: (ThemeMode) -> Unit = {},
    /** Opens a provider that needs something, or the choice of a new one for null. */
    val onProvider: (String?) -> Unit = {},
    val onDefaultModel: SetDefaultModel = { _, _, _, _ -> },
    val onListModels: (ProviderConfig, String?, (Result<List<RemoteModel>>) -> Unit) -> Unit = { _, _, _ -> },
)
