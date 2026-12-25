package dev.locus.feature.settings

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModelRef
import dev.locus.core.model.ModelRetirements
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RetirementStatus
import dev.locus.core.model.effectiveModel
import java.time.Instant

/** Which saved choice a [RetiringModel] is: a provider's default, the helper model, or the backup model at [Backup.index]. */
sealed interface ModelSlot {
    data object Default : ModelSlot

    data object Helper : ModelSlot

    data class Backup(val index: Int) : ModelSlot
}

/**
 * A saved model its maker retires (docs/design/model-retirements.md): [model] of [provider] in [slot], as [status] said
 * when the state was built. Settings warns about it and offers [replacement] if there is one; only the warning's tap switches it.
 */
data class RetiringModel(val slot: ModelSlot, val provider: ProviderConfig, val model: String, val status: RetirementStatus) {
    val replacement: String? get() = status.retirement.replacement
}

/** Every retiring model Settings warns about: providers' defaults, the helper chosen by hand, and backup models in chain order. */
data class SettingsRetirements(
    val defaults: List<RetiringModel> = emptyList(),
    val helper: RetiringModel? = null,
    val backups: List<RetiringModel> = emptyList(),
)

/**
 * The retiring models of [settings] at [now], before or after the day alike. An automatic helper isn't here: it never
 * picks a retiring model. A provider on the phone, or a host that isn't the maker's own API, has none.
 */
internal fun settingsRetirements(settings: AppSettings, now: Instant): SettingsRetirements {
    fun notice(slot: ModelSlot, provider: ProviderConfig, model: String) =
        ModelRetirements.status(provider, now, model)?.let { RetiringModel(slot, provider, model, it) }

    val cloud = settings.providers.filter { it.format != ApiFormat.ON_DEVICE }
    val helper = cloud.firstOrNull { it.id == settings.helperProviderId }
    return SettingsRetirements(
        defaults = cloud.mapNotNull { notice(ModelSlot.Default, it, it.model) },
        helper = helper?.let { notice(ModelSlot.Helper, it, settings.helperModel.ifBlank { it.model }) },
        backups = settings.fallbackModels.mapIndexedNotNull { i, ref ->
            cloud.firstOrNull { it.id == ref.providerId }?.let { notice(ModelSlot.Backup(i), it, it.effectiveModel(ref.model)) }
        },
    )
}

/**
 * [notice]'s provider as saved in [settings], moved to the replacement, or null when its default is no longer
 * [RetiringModel.model] or there is no replacement. The saved context window was for the old model, so it goes, as when one is typed in the editor.
 */
internal fun switchedProvider(settings: AppSettings, notice: RetiringModel): ProviderConfig? {
    val replacement = notice.replacement ?: return null
    // Saving confirms the address, so a provider whose address needs checking is switched in its editor instead.
    return settings.providers.firstOrNull { it.id == notice.provider.id }?.takeIf { it.model == notice.model && !it.addressUnconfirmed }?.let { saved ->
        val window = windowAfterModel(saved.contextWindow?.toString().orEmpty(), saved.model, replacement, listed = null)
        saved.copy(model = replacement, contextWindow = window.toIntOrNull())
    }
}

/** Whether [settings]' helper is still [notice]'s provider and model, so its tap may switch it. */
internal fun helperStillRetiring(settings: AppSettings, notice: RetiringModel): Boolean {
    val provider = settings.providers.firstOrNull { it.id == settings.helperProviderId && it.id == notice.provider.id }
    return provider != null && settings.helperModel.ifBlank { provider.model } == notice.model
}

/**
 * [settings]' backup chain with [notice]'s entry moved to the replacement, in the same place and the rest kept; a
 * replacement already further down the chain isn't kept twice. Null when the entry changed since the warning, or without one.
 */
internal fun switchedBackups(settings: AppSettings, notice: RetiringModel): List<ModelRef>? {
    val index = (notice.slot as? ModelSlot.Backup)?.index ?: -1
    val replacement = notice.replacement ?: return null
    val ref = settings.fallbackModels.getOrNull(index)?.takeIf { ref ->
        ref.providerId == notice.provider.id && settings.providers.firstOrNull { it.id == ref.providerId }?.effectiveModel(ref.model) == notice.model
    }
    return ref?.let { settings.fallbackModels.toMutableList().apply { set(index, ModelRef(it.providerId, replacement)) }.distinct() }
}
