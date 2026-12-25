package dev.locus.feature.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.Spacing
import dev.locus.core.model.ModelNames
import dev.locus.core.model.ReviewerMode
import dev.locus.core.ui.RetirementWarning
import dev.locus.core.ui.providerName
import dev.locus.core.designsystem.retirementNoticeText

/*
 * Settings' warnings for saved models their makers retire (docs/design/model-retirements.md): a provider's default
 * and backup models on Models, the helper model on Helper model & extras and, when the reviewer uses it, Permissions.
 * Each says where the model is set; only its Switch tap changes it.
 */

/** [notice]'s sentence: who retires the model and when, or that it was switched off, and its replacement or to choose another model. */
@Composable
private fun noticeSentence(notice: RetiringModel): String =
    retirementNoticeText(LocalResources.current, notice.status, ModelNames.display(notice.model), notice.replacement?.let(ModelNames::display))

@Composable
private fun SettingsRetirementWarning(notice: RetiringModel, text: String, onSwitch: (RetiringModel) -> Unit, modifier: Modifier = Modifier) =
    RetirementWarning(
        text = text,
        replacementName = notice.replacement?.let(ModelNames::display),
        // A default switch saves the provider, which also confirms its address: not for one whose address needs checking.
        onSwitch = { onSwitch(notice) }.takeIf { notice.slot != ModelSlot.Default || !notice.provider.addressUnconfirmed },
        modifier = modifier.fillMaxWidth().padding(top = Spacing.sm),
    )

/** A provider's default model, on Models under the providers. */
@Composable
internal fun DefaultModelRetirement(notice: RetiringModel, onSwitch: (RetiringModel) -> Unit, modifier: Modifier = Modifier) = SettingsRetirementWarning(
    notice,
    stringResource(R.string.settings_models_retirement_default, providerName(notice.provider.name), noticeSentence(notice)),
    onSwitch,
    modifier,
)

/** A backup model, on Models under the backup chain, with its place in the chain. */
@Composable
internal fun BackupModelRetirement(notice: RetiringModel, onSwitch: (RetiringModel) -> Unit, modifier: Modifier = Modifier) = SettingsRetirementWarning(
    notice,
    stringResource(
        R.string.settings_models_retirement_backup,
        (notice.slot as? ModelSlot.Backup)?.index?.plus(1) ?: 0,
        providerName(notice.provider.name),
        noticeSentence(notice),
    ),
    onSwitch,
    modifier,
)

/** The helper model chosen by hand, which the safety reviewer also uses while it is on. */
@Composable
internal fun HelperModelRetirement(notice: RetiringModel, reviewerMode: ReviewerMode, onSwitch: (RetiringModel) -> Unit, modifier: Modifier = Modifier) =
    SettingsRetirementWarning(
        notice,
        stringResource(
            if (reviewerMode == ReviewerMode.OFF) R.string.settings_extras_retirement_helper else R.string.settings_extras_retirement_helper_reviewer,
            providerName(notice.provider.name),
            noticeSentence(notice),
        ),
        onSwitch,
        modifier,
    )
