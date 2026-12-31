package dev.locus.feature.settings

import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.text.style.TextOverflow
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.automation.AutomationContract
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.KeyValueRow
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.sortedForDisplay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** One app the user answered for: [allowed] always (true, for the app signed by [signer]) or never (false). */
data class AutomationApp(val packageName: String, val label: String, val allowed: Boolean, val signer: String? = null)

data class AutomationUiState(val enabled: Boolean = false, val apps: List<AutomationApp> = emptyList(), val permission: String = AutomationContract.PERMISSION)

/** Settings → Phone and automation: whether other apps may start Locus tasks, and the apps the user answered for (docs/design/android-bridge.md). */
@HiltViewModel
class AutomationViewModel @Inject constructor(
    private val settings: SettingsRepository,
    @param:ApplicationContext private val context: Context,
) : ViewModel() {
    val state: StateFlow<AutomationUiState> = settings.settings.map { s ->
        AutomationUiState(
            enabled = s.automationEnabled,
            apps = s.automationCallers.map { (pkg, allowed) -> AutomationApp(pkg, labelOf(pkg), allowed, s.automationSigners[pkg]) }.sortedForDisplay { it.label },
            permission = AutomationContract.permission(context.packageName),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AutomationUiState())

    private fun labelOf(pkg: String): String = runCatching {
        context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    fun setEnabled(on: Boolean) = viewModelScope.launch { settings.setAutomationEnabled(on) }

    /** Forgets the answer: the app is asked about again next time. */
    fun forget(pkg: String) = viewModelScope.launch { settings.setAutomationCaller(pkg, null) }

    /** Puts back an answer [forget] dropped (the snackbar's Undo). */
    fun restore(app: AutomationApp) = viewModelScope.launch { settings.setAutomationCaller(app.packageName, app.allowed, app.signer) }
}

/** The automation part of Settings → Phone and automation, with its state. */
@Composable
internal fun rememberAutomationSections(viewModel: AutomationViewModel = hiltViewModel()): LazyListScope.() -> Unit {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // Re-read on resume: the user picks the assistant in Android's settings and comes back.
    var assistant by remember { mutableStateOf(DefaultAssistant.isLocus(context)) }
    LifecycleResumeEffect(Unit) {
        assistant = DefaultAssistant.isLocus(context)
        onPauseOrDispose { }
    }
    val feedback = Locus.feedback
    val res = LocalResources.current
    return {
        automationSections(
            state, viewModel::setEnabled, assistant,
            onForget = { app ->
                viewModel.forget(app.packageName)
                // Forgetting only means the app is asked again; Undo puts the answer back.
                feedback.show(res.getString(R.string.settings_automation_forgotten, app.label), action = res.getString(dev.locus.core.designsystem.R.string.common_undo), onAction = { viewModel.restore(app) })
            },
        ) { DefaultAssistant.openSettings(context) }
    }
}

/**
 * Locus as Android's default digital assistant (docs/design/android-bridge.md). The role isn't
 * requestable by apps (`requestable="false"` in AOSP's roles.xml), so Locus can only open the settings
 * page where the user picks it; an exported ACTION_ASSIST activity (the app's AssistLocus alias) is what
 * makes Locus eligible.
 */
internal object DefaultAssistant {
    /** True when Locus holds the assistant role; null where Android can't say (below Android 10). */
    fun isLocus(context: Context): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val roles = context.getSystemService(RoleManager::class.java) ?: return null
        return runCatching { roles.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && roles.isRoleHeld(RoleManager.ROLE_ASSISTANT) }.getOrNull()
    }

    /** Android's Default apps page, else Assist & voice input, else Settings. */
    fun openSettings(context: Context) {
        val tries = listOf(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS, Settings.ACTION_VOICE_INPUT_SETTINGS, Settings.ACTION_SETTINGS)
        for (action in tries) {
            try {
                context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (_: ActivityNotFoundException) {
                continue
            }
        }
    }
}

internal fun LazyListScope.automationSections(
    state: AutomationUiState,
    onSetEnabled: (Boolean) -> Unit,
    assistant: Boolean? = null,
    onForget: (AutomationApp) -> Unit = {},
    onOpenAssistant: () -> Unit = {},
) {
    item { SectionLabel(stringResource(R.string.settings_automation_title), large = true) }
    item {
        JoinedList {
            piece {
                SwitchRow(
                    title = stringResource(R.string.settings_automation_enable_title),
                    modifier = Modifier.setting(Setting.Automation),
                    checked = state.enabled,
                    onCheckedChange = { onSetEnabled(it) },
                    subtitle = stringResource(R.string.settings_automation_enable_subtitle),
                    icon = LocusIcons.Play,
                )
            }
        }
    }
    item {
        SectionNote(
            stringResource(R.string.settings_automation_enable_note),
            NotePadding,
        )
    }
    assistantSection(assistant, onOpenAssistant)
    if (state.apps.isNotEmpty()) {
        item { SectionLabel(stringResource(R.string.settings_automation_apps_section), large = true) }
        item {
            JoinedList {
                state.apps.forEach { app ->
                    piece {
                        ListRow(
                            title = app.label,
                            titleMaxLines = 2,
                            subtitle = stringResource(if (app.allowed) R.string.settings_automation_app_allowed else R.string.settings_automation_app_denied),
                            leading = { IconTile(if (app.allowed) LocusIcons.Check else LocusIcons.Close) },
                            trailing = {
                                TextButton(onClick = { onForget(app) }) { Text(stringResource(R.string.settings_automation_forget), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            },
                        )
                    }
                }
            }
        }
    }
    // For whoever sets up the other app: the names it needs, labelled, in mono.
    item { SectionLabel(stringResource(R.string.settings_automation_developers_section), Modifier.setting(Setting.Developers), large = true) }
    item {
        JoinedList {
            piece { KeyValueRow(stringResource(R.string.settings_automation_developers_permission), state.permission, mono = true) }
            piece {
                val uriHandler = LocalUriHandler.current
                ListRow(
                    stringResource(R.string.settings_automation_developers_intents),
                    onClick = { uriHandler.openUri(INTENTS_PAGE) },
                    trailing = { Icon(LocusIcons.OpenExternal, contentDescription = null) },
                )
            }
        }
    }
}

/** The names, extras and examples for whoever sets up the other app. */
private const val INTENTS_PAGE = "https://github.com/springmusk026/locus/blob/main/docs/design/android-bridge.md"

/** Locus as the phone's assistant app; [assistant] is null when Android doesn't say. */
private fun LazyListScope.assistantSection(assistant: Boolean?, onOpenAssistant: () -> Unit) {
    item { SectionLabel(stringResource(R.string.settings_automation_assistant_section), large = true) }
    item {
        JoinedList {
            piece {
                ListRow(
                    title = stringResource(R.string.settings_automation_assistant_title),
                    modifier = Modifier.setting(Setting.Assistant),
                    titleMaxLines = 2,
                    subtitle = stringResource(
                        when (assistant) {
                            true -> R.string.settings_automation_assistant_is_locus
                            false -> R.string.settings_automation_assistant_pick_default_apps
                            null -> R.string.settings_automation_assistant_pick_settings
                        },
                    ),
                    subtitleMaxLines = Int.MAX_VALUE,
                    // The whole row opens Android's setting; a chevron says so without taking the title's width.
                    onClick = onOpenAssistant,
                    leading = { IconTile(LocusIcons.Mic) },
                    trailing = { RowChevron() },
                )
            }
        }
    }
    item {
        SectionNote(
            stringResource(R.string.settings_automation_assistant_note),
            NotePadding,
        )
    }
}
