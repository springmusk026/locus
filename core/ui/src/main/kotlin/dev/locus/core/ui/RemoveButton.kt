package dev.locus.core.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.R as DesignR
import dev.locus.core.designsystem.Tone

/** Remove, at the end of an integration's sheet. It opens the question, which has the red button. */
@Composable
internal fun RemoveButton(onClick: () -> Unit, enabled: Boolean) =
    MainButton(stringResource(DesignR.string.common_remove), onClick, Modifier.fillMaxWidth(), enabled = enabled, tonal = true, tone = Tone.Critical)
