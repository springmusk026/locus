package dev.locus.feature.settings

import androidx.compose.foundation.layout.Box
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.rememberTypedSecret
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import dev.locus.core.designsystem.ProseField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.logins.SiteLoginStore
import dev.locus.core.designsystem.SecretContent
import dev.locus.core.designsystem.sortedForDisplay
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.R as DesignR
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.PasswordField
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.SiteLogin
import dev.locus.core.model.SiteOrigin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.ui.failureOf
import dev.locus.core.ui.userText

/** What the Saved logins page shows. Secrets are in [logins] only to be edited; the list never shows them. */
internal data class SavedLoginsState(
    val loading: Boolean = true,
    val logins: List<SiteLogin> = emptyList(),
    /** Why the logins can't be read (the vault is locked or unusable); null when they can. */
    val problem: UiText? = null,
)

@HiltViewModel
internal class SavedLoginsViewModel @Inject constructor(private val store: SiteLoginStore) : ViewModel() {
    private val _state = MutableStateFlow(SavedLoginsState())
    val state: StateFlow<SavedLoginsState> = _state.asStateFlow()

    init {
        viewModelScope.launch { store.changes.collect { reload() } }
    }

    /** Tries the vault again after it couldn't be opened. */
    fun retry() = viewModelScope.launch { reload() }

    private suspend fun reload() {
        _state.value = runCatching { SavedLoginsState(loading = false, logins = store.all().sortedForDisplay { it.title }) }
            .getOrElse {
                // The vault's own reason, from core, as it gave it.
                val reason = it.userText(UiText.Res(R.string.settings_logins_problem_locked))
                SavedLoginsState(loading = false, problem = UiText.Res(R.string.settings_logins_problem, reason))
            }
    }

    /** Saves [login]; [onDone] gets null, or what to fix. */
    fun save(login: SiteLogin, onDone: (UiText?) -> Unit) = viewModelScope.launch {
        onDone(failureOf(UiText.Res(R.string.settings_logins_save_failed)) { store.upsert(login) })
    }

    /** Deletes the login; [onDone] gets null, or why it's still there. */
    fun delete(id: String, onDone: (UiText?) -> Unit) = viewModelScope.launch {
        onDone(failureOf(UiText.Res(R.string.settings_logins_delete_failed)) { store.delete(id) })
    }
}

@Composable
internal fun SavedLoginsRoute(onBack: () -> Unit, viewModel: SavedLoginsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    SavedLoginsSettings(state, onBack, onSave = viewModel::save, onDelete = viewModel::delete, onRetry = { viewModel.retry() })
}

/**
 * Settings → Saved logins (docs/design/browser.md, "Saved logins"): the sites Locus can sign in to for
 * the user. The whole page is marked sensitive (Android 15+), so screen sharing and recording hide it.
 */
@Composable
internal fun SavedLoginsSettings(
    state: SavedLoginsState,
    onBack: () -> Unit,
    onSave: (SiteLogin, (UiText?) -> Unit) -> Unit,
    onDelete: (String, (UiText?) -> Unit) -> Unit,
    onRetry: () -> Unit = {},
    /** The login open in the editor at first; for screenshots. */
    initialEditing: SiteLogin? = null,
) {
    SecretContent()
    // By id, so the open editor comes back after a rotation (#554); its password stays in memory only.
    var editingId by rememberSaveable { mutableStateOf(initialEditing?.id) }
    var newLogin by rememberSaveable { mutableStateOf(initialEditing?.takeIf { l -> state.logins.none { it.id == l.id } }?.id) }
    val editing: SiteLogin? = editingId?.let { id ->
        initialEditing?.takeIf { it.id == id } ?: state.logins.firstOrNull { it.id == id } ?: SiteLogin(id, "", "", "").takeIf { id == newLogin }
    }
    val edit: (SiteLogin?) -> Unit = { login ->
        editingId = login?.id
        newLogin = login?.id?.takeIf { id -> state.logins.none { it.id == id } }
    }

    SettingsPageScaffold(stringResource(R.string.settings_logins_title), onBack, ready = !state.loading && state.problem == null) {
        state.problem?.let { problem ->
            item {
                Banner(problem.asString(), Tone.Critical, NotePadding) {
                    TextButton(onClick = onRetry) { Text(stringResource(DesignR.string.common_retry)) }
                }
            }
        }
        if (state.loading && state.problem == null) item { LoadingState(Modifier.fillParentMaxSize()) }
        if (state.problem == null && !state.loading) {
            item { SectionLabel(stringResource(R.string.settings_logins_section), large = true) }
            item {
                JoinedList {
                    state.logins.forEach { login ->
                        piece {
                            ListRow(
                                title = login.title,
                                subtitle = loginSubtitle(login),
                                onClick = { edit(login) },
                                leading = { IconTile(LocusIcons.Key) },
                                trailing = { RowChevron() },
                            )
                        }
                    }
                    piece { Box(Modifier.setting(Setting.AddLogin)) { AddRow(stringResource(R.string.settings_logins_add)) { edit(SiteLogin(UUID.randomUUID().toString(), "", "", "")) } } }
                }
            }
            item {
                SectionNote(
                    stringResource(R.string.settings_logins_note),
                    NotePadding,
                )
            }
        }
    }

    SheetFor(editing?.let { it to state }) { (login, state) ->
        LoginEditor(
            initial = login,
            isNew = state.logins.none { it.id == login.id },
            others = state.logins.filter { it.id != login.id },
            onSave = onSave,
            onDelete = { done -> onDelete(login.id, done) },
            onDone = { edit(null) },
        )
    }
}

/** "alice · github.com · codes": who, where, and whether Locus makes the one-time codes. */
@Composable
internal fun loginSubtitle(login: SiteLogin): String = listOfNotNull(
    login.username.ifBlank { null },
    SiteOrigin.host(login.origin).takeIf { login.label.isNotBlank() },
    stringResource(R.string.settings_logins_codes).takeIf { login.totpSecret != null },
).let { parts -> if (parts.isEmpty()) SiteOrigin.host(login.origin) else summaryJoin(parts) }

@Composable
private fun LoginEditor(
    initial: SiteLogin,
    isNew: Boolean,
    /** The other saved logins: one for the same site is replaced by this one, after the user confirms. */
    others: List<SiteLogin>,
    onSave: (SiteLogin, (UiText?) -> Unit) -> Unit,
    onDelete: ((UiText?) -> Unit) -> Unit,
    onDone: () -> Unit,
) {
    var site by rememberSaveable { mutableStateOf(initial.origin) }
    var username by rememberSaveable { mutableStateOf(initial.username) }
    // Blank while editing a saved one: the saved password stays unless something is typed.
    var password by rememberTypedSecret("login-password:${initial.id}")
    var totp by rememberTypedSecret("login-totp:${initial.id}")
    var removeTotp by rememberSaveable { mutableStateOf(false) }
    var label by rememberSaveable { mutableStateOf(initial.label) }
    var error by remember { mutableStateOf<UiText?>(null) }
    var saving by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmReplace by remember { mutableStateOf(false) }
    val origin = SiteOrigin.of(site.trim().let { if ("://" in it || it.isEmpty()) it else "https://$it" })
    val replaced = others.firstOrNull { it.origin == origin }
    val finish = { problem: UiText? ->
        saving = false
        if (problem == null) onDone() else error = problem
    }
    val save = {
        saving = true
        error = null
        val saved = initial.copy(
            origin = origin.orEmpty(),
            username = username,
            password = password.ifEmpty { initial.password },
            totpSecret = when {
                removeTotp -> null
                totp.isNotBlank() -> totp
                else -> initial.totpSecret
            },
            label = label,
            createdAt = if (isNew) System.currentTimeMillis() else initial.createdAt,
        )
        onSave(saved, finish)
    }

    val unsaved = site != initial.origin || username != initial.username || label != initial.label || password.isNotEmpty() || totp.isNotEmpty() || removeTotp
    LocusSheet(
        title = if (isNew) stringResource(R.string.settings_logins_add) else initial.title,
        subtitle = stringResource(R.string.settings_logins_editor_subtitle),
        onDismiss = onDone,
        action = stringResource(if (saving) R.string.settings_logins_saving else R.string.settings_logins_save),
        actionEnabled = !saving && origin != null && (password.isNotEmpty() || !isNew),
        unsavedChanges = unsaved,
        problem = error?.asString(),
        onAction = { if (replaced != null) confirmReplace = true else save() },
    ) {
        OutlinedTextField(
            site, { site = it.trim(); error = null },
            label = { Text(stringResource(R.string.settings_logins_site)) },
            placeholder = { Text(stringResource(R.string.settings_logins_site_placeholder)) },
            supportingText = origin?.takeIf { it != site.trim() }?.let { { Text(stringResource(R.string.settings_logins_saved_as, it)) } },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth(),
        )
        replaced?.let { Banner(stringResource(R.string.settings_logins_replaces, it.title), Tone.Caution) }
        OutlinedTextField(
            username, { username = it },
            label = { Text(stringResource(R.string.settings_logins_username)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth(),
        )
        PasswordField(
            password, { password = it; error = null }, stringResource(R.string.settings_logins_password),
            supportingText = if (isNew) null else stringResource(R.string.settings_logins_keep_saved),
        )
        PasswordField(
            totp, { totp = it; removeTotp = false; error = null }, stringResource(R.string.settings_logins_totp),
            supportingText = stringResource(
                when {
                    removeTotp -> R.string.settings_logins_totp_removed
                    initial.totpSecret != null -> R.string.settings_logins_keep_saved
                    else -> R.string.settings_logins_totp_hint
                },
            ),
            imeAction = ImeAction.Next,
        )
        if (initial.totpSecret != null && !removeTotp && totp.isEmpty()) {
            TextButton(onClick = { removeTotp = true }) { Text(stringResource(R.string.settings_logins_totp_remove)) }
        }
        ProseField(
            label, { label = it },
            label = stringResource(R.string.settings_logins_name),
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        )
        if (!isNew) {
            if (confirmDelete) {
                Banner(stringResource(R.string.settings_logins_delete_message, initial.title), Tone.Critical, title = stringResource(R.string.settings_logins_delete_title)) {
                    TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.settings_logins_delete_cancel)) }
                    TextButton(enabled = !saving, onClick = { saving = true; error = null; onDelete(finish) }) { Text(stringResource(R.string.settings_logins_delete_confirm), color = Locus.colors.onCriticalContainer) }
                }
            } else {
                MainButton(stringResource(R.string.settings_logins_delete_title), onClick = { confirmDelete = true }, Modifier.fillMaxWidth(), tonal = true, tone = Tone.Critical)
            }
        }
    }
    SheetFor(replaced?.takeIf { confirmReplace }) { old ->
        ConfirmSheet(
            title = stringResource(R.string.settings_logins_replace_title, old.title),
            message = stringResource(R.string.settings_logins_replace_message),
            confirmLabel = stringResource(R.string.settings_logins_replace_confirm),
            tone = Tone.Critical,
            onConfirm = { confirmReplace = false; save() },
            onDismiss = { confirmReplace = false },
        )
    }
}

