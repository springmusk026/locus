package dev.locus.feature.settings

import android.content.res.Resources
import androidx.annotation.StringRes
import dev.locus.core.designsystem.Accent
import dev.locus.core.designsystem.AppLocale
import dev.locus.core.designsystem.accentFor
import dev.locus.core.designsystem.destinationPath
import dev.locus.core.designsystem.labelRes
import dev.locus.core.integrations.Integrations
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.HelperPrompt
import dev.locus.core.ui.displayName
import dev.locus.core.ui.summaryText
import dev.locus.core.ui.R as UiR

/**
 * Every setting Settings' search knows, with the page it is on. [title] and [about] are the very strings its row shows, so
 * search can't say something else; [words] is what people call it otherwise, in each language. A setting inside a sheet
 * names the row that opens it as [at].
 *
 * `SettingsIndexTest` fails when a page has a row, a switch or a section that isn't here, and when one of these is no longer
 * on its page. A new setting is a line here, its words in the five languages, and `Modifier.setting(Setting.X)` on its row.
 */
internal enum class Setting(
    val page: SettingsPage,
    @param:StringRes val title: Int,
    @param:StringRes val words: Int,
    @param:StringRes val about: Int? = null,
    val at: Setting? = null,
) {
    Theme(SettingsPage.Appearance, R.string.settings_appearance_theme_section, R.string.settings_find_theme, R.string.settings_appearance_theme_system_subtitle),
    PureBlack(SettingsPage.Appearance, R.string.settings_appearance_pure_black_title, R.string.settings_find_pure_black, R.string.settings_appearance_pure_black_subtitle),
    WallpaperColours(SettingsPage.Appearance, R.string.settings_appearance_dynamic_title, R.string.settings_find_wallpaper, R.string.settings_appearance_dynamic_subtitle),
    TextSize(SettingsPage.Appearance, R.string.settings_appearance_text_section, R.string.settings_find_text_size, R.string.settings_appearance_text_note),
    StartInLastChat(SettingsPage.Appearance, R.string.settings_appearance_start_title, R.string.settings_find_start, R.string.settings_appearance_start_subtitle),
    Language(SettingsPage.Appearance, R.string.settings_language_title, R.string.settings_find_language),

    Providers(SettingsPage.Models, R.string.settings_models_providers_section, R.string.settings_find_providers, R.string.settings_models_providers_note),
    AddProvider(SettingsPage.Models, R.string.settings_models_add_provider, R.string.settings_find_add_provider),
    ApiKey(SettingsPage.Models, R.string.settings_models_api_key, R.string.settings_find_api_key, at = Providers),
    BackupKeys(SettingsPage.Models, R.string.settings_models_backup_keys, R.string.settings_find_backup_keys, R.string.settings_models_backup_keys_hint, Providers),
    BaseUrl(SettingsPage.Models, R.string.settings_models_base_url, R.string.settings_find_base_url, at = Providers),
    ProviderModel(SettingsPage.Models, R.string.settings_models_model, R.string.settings_find_model, at = Providers),
    Effort(SettingsPage.Models, R.string.settings_models_effort, R.string.settings_find_effort, R.string.settings_models_effort_note, Providers),
    ContextWindow(SettingsPage.Models, R.string.settings_models_context_window, R.string.settings_find_context, R.string.settings_models_context_window_hint, Providers),
    LongestReply(SettingsPage.Models, R.string.settings_models_longest_reply, R.string.settings_find_longest_reply, R.string.settings_models_longest_reply_hint, Providers),
    FastMode(SettingsPage.Models, R.string.settings_models_fast, R.string.settings_find_fast, R.string.settings_models_fast_hint, Providers),
    PickerModels(SettingsPage.Models, R.string.settings_models_picker_title, R.string.settings_find_picker, at = Providers),
    TestConnection(SettingsPage.Models, R.string.settings_models_test_title, R.string.settings_find_test, at = Providers),
    ExtraHeaders(SettingsPage.Models, R.string.settings_pnet_headers_section, R.string.settings_find_headers, R.string.settings_pnet_headers_note, Providers),
    ExtraFields(SettingsPage.Models, R.string.settings_fields_title, R.string.settings_find_fields, R.string.settings_fields_note, Providers),
    Http1(SettingsPage.Models, R.string.settings_pnet_http1_title, R.string.settings_find_http1, R.string.settings_pnet_http1_subtitle, Providers),
    UsageLimits(SettingsPage.Models, UiR.string.ui_usage_title, R.string.settings_find_usage, UiR.string.ui_usage_hint),
    CodingAgents(SettingsPage.Models, R.string.settings_models_agents_title, R.string.settings_find_coding_agents, R.string.settings_models_agents_note),
    BackupModels(SettingsPage.Models, R.string.settings_models_backup_section, R.string.settings_find_backup_models, R.string.settings_models_backup_note),
    ModelDetails(SettingsPage.Models, R.string.settings_models_catalog_title, R.string.settings_find_model_details, R.string.settings_models_catalog_subtitle),
    OnDeviceModels(SettingsPage.Models, R.string.settings_models_on_device_title, R.string.settings_find_on_device, R.string.settings_models_on_device_note),
    SearchModels(SettingsPage.Models, R.string.settings_ondevice_add_search, R.string.settings_find_search_models, R.string.settings_ondevice_add_search_subtitle, OnDeviceModels),
    ModelFromUrl(SettingsPage.Models, R.string.settings_ondevice_add_url, R.string.settings_find_model_url, R.string.settings_ondevice_add_url_subtitle, OnDeviceModels),
    ImportModel(SettingsPage.Models, R.string.settings_ondevice_add_file, R.string.settings_find_import_model, R.string.settings_ondevice_add_file_subtitle, OnDeviceModels),

    HelperModel(SettingsPage.Extras, R.string.settings_extras_helper_title, R.string.settings_find_helper_model, R.string.settings_extras_helper_note),
    ChatNames(SettingsPage.Extras, R.string.settings_extras_auto_title_title, R.string.settings_find_chat_names, R.string.settings_extras_auto_title_subtitle),
    FollowUps(SettingsPage.Extras, R.string.settings_extras_suggest_title, R.string.settings_find_follow_ups, R.string.settings_extras_suggest_subtitle),
    LearnAfterTasks(SettingsPage.Extras, R.string.settings_extras_reflect_title, R.string.settings_find_learn, R.string.settings_extras_reflect_subtitle),
    Prompts(SettingsPage.Extras, R.string.settings_extras_prompts_section, R.string.settings_find_prompts, R.string.settings_extras_prompts_note),

    Proxy(SettingsPage.Network, R.string.settings_network_proxy_section, R.string.settings_find_proxy, R.string.settings_network_proxy_note),
    Certificates(SettingsPage.Network, R.string.settings_network_certificates_section, R.string.settings_find_certificates, R.string.settings_network_certificates_note),
    ImportCertificate(SettingsPage.Network, R.string.settings_network_import, R.string.settings_find_import_certificate),

    Identity(SettingsPage.Agent, R.string.settings_agent_identity_title, R.string.settings_find_identity, R.string.settings_agent_identity_subtitle),
    Instructions(SettingsPage.Agent, R.string.settings_agent_instructions_section, R.string.settings_find_instructions, R.string.settings_agent_instructions_note),
    TaskBudget(SettingsPage.Agent, R.string.settings_agent_budget_section, R.string.settings_find_budget, R.string.settings_agent_budget_note),
    MemoryApproval(SettingsPage.Agent, R.string.settings_agent_memory_ask_title, R.string.settings_find_memory, R.string.settings_agent_memory_note_outside),
    AiDisclosure(SettingsPage.Agent, R.string.settings_agent_disclosure_title, R.string.settings_find_disclosure, R.string.settings_agent_disclosure_subtitle),
    ClearOldResults(SettingsPage.Agent, R.string.settings_agent_cold_clearing_title, R.string.settings_find_clearing, R.string.settings_agent_cold_clearing_subtitle),
    HelperReports(SettingsPage.Agent, R.string.settings_agent_helper_reports_title, R.string.settings_find_helper_reports, R.string.settings_agent_helper_reports_subtitle),
    HelperTimeLimit(SettingsPage.Agent, R.string.settings_agent_time_limit_section, R.string.settings_find_helper_time, R.string.settings_agent_time_limit_note),
    TaskSteps(SettingsPage.Agent, R.string.settings_agent_task_steps_section, R.string.settings_find_task_steps),

    Auto(SettingsPage.Permissions, R.string.settings_permissions_auto_title, R.string.settings_find_auto, R.string.settings_permissions_auto_note),
    Reviewer(SettingsPage.Permissions, R.string.settings_permissions_reviewer_section, R.string.settings_find_reviewer, R.string.settings_permissions_reviewer_note),
    ReviewerOutward(SettingsPage.Permissions, R.string.settings_permissions_outward_title, R.string.settings_find_reviewer_outward, R.string.settings_permissions_outward_subtitle, Reviewer),
    Tools(SettingsPage.Permissions, R.string.settings_permissions_tools_section, R.string.settings_find_tools, R.string.settings_permissions_tools_note),
    Remembered(SettingsPage.Permissions, R.string.settings_permissions_remembered_section, R.string.settings_find_remembered, R.string.settings_permissions_remembered_note),

    BatteryOptimisation(SettingsPage.Battery, R.string.settings_battery_optimisation_title, R.string.settings_find_battery_optimisation, R.string.settings_battery_optimisation_note),
    LongRuns(SettingsPage.Battery, R.string.settings_battery_long_title, R.string.settings_find_long_runs, R.string.settings_battery_long_subtitle),
    PauseExtras(SettingsPage.Battery, R.string.settings_battery_pause_title, R.string.settings_find_pause, R.string.settings_battery_pause_subtitle),
    AskOnDevice(SettingsPage.Battery, R.string.settings_battery_ask_title, R.string.settings_find_ask_on_device, R.string.settings_battery_ask_subtitle),
    TasksBatteryNotLow(SettingsPage.Battery, R.string.settings_battery_not_low_title, R.string.settings_find_tasks_battery, R.string.settings_battery_not_low_subtitle),
    TasksCharging(SettingsPage.Battery, R.string.settings_battery_charging_title, R.string.settings_find_tasks_charging, R.string.settings_battery_charging_subtitle),
    TasksWifi(SettingsPage.Battery, R.string.settings_battery_wifi_title, R.string.settings_find_tasks_wifi, R.string.settings_battery_wifi_subtitle),
    DownloadsWifi(SettingsPage.Battery, R.string.settings_battery_downloads_title, R.string.settings_find_downloads, R.string.settings_battery_downloads_subtitle),

    SpeechSpeed(SettingsPage.Voice, R.string.settings_voice_speaking_section, R.string.settings_find_speech_speed, R.string.settings_voice_speed_note),
    SpeechEngine(SettingsPage.Voice, R.string.settings_voice_engine_title, R.string.settings_find_speech_engine, R.string.settings_voice_engine_subtitle),
    OwnVoice(SettingsPage.Voice, R.string.settings_voice_own_title, R.string.settings_find_own_voice, R.string.settings_voice_own_subtitle),
    ListenAfterReply(SettingsPage.Voice, R.string.settings_voice_listen_title, R.string.settings_find_listen, R.string.settings_voice_listen_subtitle),
    SayStatus(SettingsPage.Voice, R.string.settings_voice_status_title, R.string.settings_find_say_status, R.string.settings_voice_status_subtitle),
    Interrupt(SettingsPage.Voice, R.string.settings_voice_interrupt_title, R.string.settings_find_interrupt, R.string.settings_voice_interrupt_subtitle),
    ListenLanguage(SettingsPage.Voice, R.string.settings_voice_language_title, R.string.settings_find_listen_language, R.string.settings_voice_language_note),
    ListenApp(SettingsPage.Voice, R.string.settings_voice_app_title, R.string.settings_find_listen_app, R.string.settings_voice_app_note),
    WhenToSend(SettingsPage.Voice, R.string.settings_voice_pause_title, R.string.settings_find_when_to_send, R.string.settings_voice_pause_note),

    Calendar(SettingsPage.Phone, R.string.settings_phone_calendar_section, R.string.settings_find_calendar, R.string.settings_phone_calendar_note),
    ReminderTiming(SettingsPage.Phone, R.string.settings_phone_exact_title, R.string.settings_find_reminder_timing, R.string.settings_phone_reminders_note),
    Notifications(SettingsPage.Phone, R.string.settings_phone_notifications_title, R.string.settings_find_notifications),
    TextSelection(SettingsPage.Phone, R.string.settings_phone_text_title, R.string.settings_find_text_selection, R.string.settings_phone_text_subtitle),
    Automation(SettingsPage.Phone, R.string.settings_automation_enable_title, R.string.settings_find_automation, R.string.settings_automation_enable_subtitle),
    AnsweredApps(SettingsPage.Phone, R.string.settings_automation_apps_section, R.string.settings_find_answered_apps, at = Automation),
    Assistant(SettingsPage.Phone, R.string.settings_automation_assistant_title, R.string.settings_find_assistant, R.string.settings_automation_assistant_note),
    Developers(SettingsPage.Phone, R.string.settings_automation_developers_section, R.string.settings_find_developers),

    IntegrationKeys(SettingsPage.Integrations, R.string.settings_integrations_title, R.string.settings_find_integrations),
    Connectors(SettingsPage.Integrations, R.string.settings_integrations_connectors_title, R.string.settings_find_connectors, R.string.settings_integrations_connectors_subtitle),
    HomeServices(SettingsPage.Integrations, R.string.settings_integrations_home_title, R.string.settings_find_home, R.string.settings_integrations_home_subtitle),

    Machines(SettingsPage.Ssh, R.string.settings_ssh_section, R.string.settings_find_machines, R.string.settings_ssh_note),
    AddMachine(SettingsPage.Ssh, R.string.settings_ssh_add, R.string.settings_find_add_machine),
    ConnectionDrops(SettingsPage.Ssh, R.string.settings_ssh_drop_section, R.string.settings_find_connection_drops, R.string.settings_ssh_drop_note),

    AddLogin(SettingsPage.Logins, R.string.settings_logins_add, R.string.settings_find_add_login, R.string.settings_logins_note),

    BackUpNow(SettingsPage.Backup, R.string.settings_backup_now_title, R.string.settings_find_back_up_now, R.string.settings_backup_note),
    BackupWorkspace(SettingsPage.Backup, R.string.settings_backup_workspace_title, R.string.settings_find_backup_workspace, R.string.settings_backup_workspace_subtitle),
    BackupVault(SettingsPage.Backup, R.string.settings_backup_vault_title, R.string.settings_find_backup_vault, R.string.settings_backup_vault_subtitle),
    AutoBackup(SettingsPage.Backup, R.string.settings_auto_backup_switch, R.string.settings_find_auto_backup, R.string.settings_auto_backup_note),
    AutoBackupOften(SettingsPage.Backup, R.string.settings_auto_backup_frequency, R.string.settings_find_auto_backup_often, at = AutoBackup),
    AutoBackupFolder(SettingsPage.Backup, R.string.settings_auto_backup_folder, R.string.settings_find_auto_backup_folder, at = AutoBackup),
    AutoBackupKeep(SettingsPage.Backup, R.string.settings_auto_backup_keep, R.string.settings_find_auto_backup_keep, R.string.settings_auto_backup_keep_note, AutoBackup),
    AutoBackupPassword(SettingsPage.Backup, R.string.settings_auto_backup_password, R.string.settings_find_auto_backup_password, R.string.settings_auto_backup_password_subtitle, AutoBackup),
    Restore(SettingsPage.Backup, R.string.settings_backup_restore_title, R.string.settings_find_restore, R.string.settings_backup_restore_note),
    ImportChats(SettingsPage.Backup, R.string.settings_import_title, R.string.settings_find_import_chats, R.string.settings_import_subtitle),

    Updates(SettingsPage.About, R.string.settings_updates_section, R.string.settings_find_updates),
    BetaVersions(SettingsPage.About, R.string.settings_updates_beta_title, R.string.settings_find_beta, R.string.settings_updates_beta_subtitle, Updates),
    TelegramChannel(SettingsPage.About, R.string.settings_about_telegram_title, R.string.settings_find_telegram_channel, R.string.settings_about_telegram_subtitle),
    PrivacyMap(SettingsPage.About, R.string.settings_about_privacy_map_title, R.string.settings_find_privacy_map, R.string.settings_about_privacy_map_subtitle),
    PrivacyPolicy(SettingsPage.About, R.string.settings_about_privacy_policy_title, R.string.settings_find_privacy_policy, R.string.settings_about_privacy_policy_subtitle),
    Lock(SettingsPage.About, R.string.settings_lock_title, R.string.settings_find_lock, R.string.settings_lock_subtitle),
    LockAfter(SettingsPage.About, R.string.settings_lock_after_title, R.string.settings_find_lock_after, R.string.settings_lock_after_subtitle, Lock),
    RunSetup(SettingsPage.About, R.string.settings_about_setup_title, R.string.settings_find_setup, R.string.settings_about_setup_subtitle),
    Version(SettingsPage.About, R.string.settings_about_section, R.string.settings_find_version, R.string.settings_about_app_subtitle),

    WakeTime(SettingsPage.Diagnostics, R.string.settings_diagnostics_wake_title, R.string.settings_find_wake_time),
    PhoneMemory(SettingsPage.Diagnostics, R.string.settings_diagnostics_memory_section, R.string.settings_find_phone_memory),
    Problems(SettingsPage.Diagnostics, R.string.settings_diagnostics_problems_section, R.string.settings_find_problems, R.string.settings_diagnostics_problems_note),
    StorageUse(SettingsPage.Storage, R.string.settings_storage_uses_section, R.string.settings_find_storage, R.string.settings_storage_note),
    CheckProviders(SettingsPage.SelfTest, R.string.settings_selftest_providers_title, R.string.settings_find_check_providers, R.string.settings_selftest_providers_note);

    /** What its row calls itself to a search that opens its page ([settingAnchor]). */
    val anchor: String get() = (at ?: this).name

    companion object {
        /** Those whose title alone doesn't say what they are among other hits: "From a URL", "Telegram channel". */
        val EXPLAINED = setOf(TelegramChannel, SearchModels, ModelFromUrl, ImportModel)

        /** Rows made from a list of the app's own or the user's: each is found by its name, and has its own place. */
        fun integration(id: String) = "integration:$id"
        fun prompt(prompt: HelperPrompt) = "prompt:${prompt.name}"
        fun tools(group: Accent) = "tools:${group.name}"
        fun provider(id: String) = "provider:$id"
        fun machine(id: String) = "machine:$id"
    }
}

/** What isn't in this build or on this phone, and so isn't found: its row isn't there either. */
internal fun settingsNotHere(state: SettingsUiState, privacyUrl: String, updates: UpdatesUiState): Set<Setting> = buildSet {
    if (!updates.offersBetas) add(Setting.BetaVersions)
    if (!AppLocale.supported) add(Setting.Language)
    if (privacyPolicyLink(privacyUrl) == null) add(Setting.PrivacyPolicy)
    if (state.providers.none { it.config.format != ApiFormat.ON_DEVICE }) add(Setting.BackupModels)
}

/**
 * Everything Settings' search finds, in the language of [res]: the pages, every [Setting], and what [state] lists: the
 * integrations, the tools by group, the prompts, and the user's providers and machines by their names.
 */
internal fun settingEntries(res: Resources, state: SettingsUiState, notHere: Set<Setting> = emptySet()): List<SettingEntry> {
    fun on(page: SettingsPage, title: String, anchor: String?, about: String = "", words: String = "", explained: Boolean = false) =
        SettingEntry(title, page.path(res), page, anchor, about, words, explained)
    return buildList {
        SettingsPage.entries.filter { it != SettingsPage.Hub }.forEach { page ->
            add(SettingEntry(res.getString(page.title), page.parent?.takeIf { it != SettingsPage.Hub }?.path(res).orEmpty(), page))
        }
        Setting.entries.filter { it !in notHere }.forEach { s ->
            add(on(s.page, res.getString(s.title), s.anchor, s.about?.let(res::getString).orEmpty(), res.getString(s.words), explained = s in Setting.EXPLAINED))
        }
        Integrations.all.forEach { add(on(SettingsPage.Integrations, it.displayName(res), Setting.integration(it.id), it.summaryText(res), explained = true)) }
        HelperPrompt.entries.forEach { add(on(SettingsPage.Extras, res.getString(it.labelRes), Setting.prompt(it), words = res.getString(R.string.settings_find_prompts))) }
        state.tools.groupBy { accentFor(it.name).first }.forEach { (group, tools) ->
            add(on(SettingsPage.Permissions, res.getString(groupTitle(group)), Setting.tools(group), words = tools.joinToString { it.name }))
        }
        state.providers.forEach { add(on(SettingsPage.Models, it.config.name, Setting.provider(it.config.id), words = it.config.model)) }
        state.sshHosts.forEach { add(on(SettingsPage.Ssh, it.alias, Setting.machine(it.id), words = it.host)) }
    }
}

/** "Models and network → Network": where a page is, without the word Settings, which every hit would start with. */
private fun SettingsPage.path(res: Resources): String =
    destinationPath(*generateSequence(this) { it.parent }.takeWhile { it != SettingsPage.Hub }.map { res.getString(it.title) }.toList().reversed().toTypedArray())
