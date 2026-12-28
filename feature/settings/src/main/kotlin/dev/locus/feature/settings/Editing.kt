package dev.locus.feature.settings

import dev.locus.core.model.ProviderConfig

/** Hears how a save went: null once it's saved, else why not, for the editor to show and stay open. */
internal typealias SaveResult = (dev.locus.core.designsystem.UiText?) -> Unit

/** The sheet open in Settings → Models. */
/** The open editor with what it shows beside its provider: a sheet on its way out keeps both ([dev.locus.core.designsystem.SheetFor]). */
internal data class OpenEditor(val editing: Editing, val state: SettingsUiState, val connectionTests: ConnectionTests)

internal sealed interface Editing {
    data object PickPreset : Editing
    data object AddFallback : Editing
    data class Provider(val config: ProviderConfig, val isNew: Boolean, val hasKey: Boolean, val isDefault: Boolean, val hasBackupKeys: Boolean = false) : Editing

    /** A provider the agent drafted, open for review (docs/design/provider-drafts.md). */
    data class Draft(val id: String) : Editing
}

/**
 * The open sheet across a rotation, a fold or a theme change (#554). A provider's config holds no secret (its key
 * is in the vault, and a key being typed stays in memory: [dev.locus.core.designsystem.rememberTypedSecret]), so it's kept as JSON.
 */
internal val EditingSaver = androidx.compose.runtime.saveable.listSaver<Editing?, Any>(
    save = { e ->
        when (e) {
            null -> emptyList()
            Editing.PickPreset -> listOf("preset")
            Editing.AddFallback -> listOf("fallback")
            is Editing.Draft -> listOf("draft", e.id)
            is Editing.Provider -> listOf("provider", kotlinx.serialization.json.Json.encodeToString(ProviderConfig.serializer(), e.config), e.isNew, e.hasKey, e.isDefault, e.hasBackupKeys)
        }
    },
    restore = { v ->
        when (v.firstOrNull()) {
            "preset" -> Editing.PickPreset
            "fallback" -> Editing.AddFallback
            "draft" -> Editing.Draft(v[1] as String)
            "provider" -> runCatching {
                Editing.Provider(kotlinx.serialization.json.Json.decodeFromString(ProviderConfig.serializer(), v[1] as String), v[2] as Boolean, v[3] as Boolean, v[4] as Boolean, v[5] as Boolean)
            }.getOrNull()
            else -> null
        }
    },
)

/** A provider editor's cloud fields ([dev.locus.core.model.CloudForm]) across recreation; null for other providers. */
internal val CloudFormSaver = androidx.compose.runtime.saveable.listSaver<dev.locus.core.model.CloudForm?, String>(
    save = { f -> if (f == null) emptyList() else listOf(f.kind.name, f.region, f.project, f.location) },
    restore = { v -> if (v.size < CLOUD_FORM_FIELDS) null else dev.locus.core.model.CloudForm(dev.locus.core.model.CloudKind.valueOf(v[0]), v[1], v[2], v[3]) },
)

private const val CLOUD_FORM_FIELDS = 4
