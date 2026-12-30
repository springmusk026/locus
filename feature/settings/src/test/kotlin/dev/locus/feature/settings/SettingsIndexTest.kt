package dev.locus.feature.settings

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.pathRes
import dev.locus.core.model.SettingsDestination
import java.io.File
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Search in Settings can't go stale (docs/design/settings-search.md): every row, switch and section of its pages is in
 * [Setting] or named here with the reason it isn't, and every [Setting] is on a page under the title it is found by.
 */
@RunWith(RobolectricTestRunner::class)
class SettingsIndexTest {
    private val res: Resources get() = ApplicationProvider.getApplicationContext<Context>().resources

    private fun res(language: String): Resources {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }).resources
    }

    private val sources = File("src/main/kotlin/dev/locus/feature/settings").walk().filter { it.extension == "kt" }
        .filter { it.name !in setOf("Setting.kt", "SettingsPages.kt") }.associate { it.name to it.readText() }

    private val titles = (Setting.entries.map { it.title } + SettingsPage.entries.map { it.title }).map(res::getResourceEntryName).toSet()

    @Test
    fun `every row of a page can be found, or says here why not`() {
        val found = HashSet<String>()
        val missing = sources.filterKeys { it !in NOT_SETTINGS }.flatMap { (file, text) ->
            RowTitles.of(text).filter { it !in titles }.onEach(found::add)
                .filter { it !in ELSEWHERE }.map { "$file: ${res.getString(id(it))} ($it)" }
        }
        assertTrue(
            missing.isEmpty(),
            "Settings' search doesn't know these. Add each to Setting, with its words in the five languages and Modifier.setting(…) on its row, " +
                "or to ELSEWHERE with the reason it isn't a setting:\n" + missing.joinToString("\n"),
        )
        assertEquals(emptySet(), ELSEWHERE.keys - found, "No longer on any page: remove them from ELSEWHERE")
    }

    @Test
    fun `every setting is on its page, marked for search and under the title it is found by`() {
        val all = sources.values.joinToString("\n")
        val problems = Setting.entries.mapNotNull { s ->
            val title = "R.string.${res.getResourceEntryName(s.title)}"
            val places = Regex("""\bsetting\(Setting\.${s.name}\)""").findAll(all).map { all.substring(maxOf(0, it.range.first - NEAR), minOf(all.length, it.range.last + NEAR)) }.toList()
            when {
                !Regex("""\b${Regex.escape(title)}\b""").containsMatchIn(all) && title.removePrefix("R.string.").startsWith("settings_") -> "${s.name}: nothing is called $title"
                s.at != null && places.isNotEmpty() -> "${s.name} has a place of its own: remove its `at`"
                s.at != null -> null
                places.isEmpty() -> "${s.name}: no row has Modifier.setting(Setting.${s.name})"
                title.removePrefix("R.string.").startsWith("settings_") && places.none { title in it } && s !in SAID_NEARBY -> "${s.name}: its row isn't titled $title"
                else -> null
            }
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun `every setting has everyday words in each language`() {
        val problems = LANGUAGES.flatMap { language ->
            val here = res(language)
            Setting.entries.filter { s -> here.getString(s.words).split(',', '،', '、', '，').count { it.isNotBlank() } < 2 }.map { "$language: ${it.name}" }
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    /** By its title as typed, and by its title in capitals without accents, each is among the first hits. */
    @Test
    fun `every setting is found by its own title in each language`() {
        val problems = LANGUAGES.flatMap { language ->
            val search = SettingsSearch(settingEntries(res(language), SettingsUiState(loading = false)))
            Setting.entries.mapNotNull { s ->
                val title = res(language).getString(s.title)
                val at = search.find(title).indexOfFirst { it.title == title }
                if (at in 0 until FIRST_HITS) null else "$language: $title is hit $at"
            }
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    /** What a link or a message calls a page ("Settings → Models and network → Network") is what the page and its row are titled. */
    @Test
    fun `a link names its page as Settings does, in each language`() {
        LANGUAGES.forEach { language ->
            val here = res(language)
            SettingsDestination.entries.forEach { link ->
                val pages = generateSequence(settingsPageFor(link)) { it.parent }.filter { it != SettingsPage.Hub }.map { it.title }.toList().reversed()
                val titles = pages + when (link) {
                    SettingsDestination.Automation -> listOf(R.string.settings_automation_title)
                    SettingsDestination.OnDeviceModels -> listOf(R.string.settings_models_on_device_title)
                    else -> emptyList()
                }
                assertEquals(titles.map(here::getString), link.pathRes().map(here::getString), "$language: $link")
            }
        }
    }

    @Test
    fun `everyday words, slips and missing accents lead to the setting`() {
        listOf(
            Triple("en", "dark mode", Setting.Theme), Triple("en", "batery", Setting.BatteryOptimisation), Triple("en", "proxi", Setting.Proxy),
            Triple("en", "passcode", Setting.Lock), Triple("en", "font size", Setting.TextSize),
            Triple("es", "modo oscuro", Setting.Theme), Triple("es", "bateria", Setting.BatteryOptimisation),
            Triple("pt", "notificacoes", Setting.Notifications), Triple("pt", "modo escuro", Setting.Theme),
            Triple("zh-Hans", "深色", Setting.Theme), Triple("zh-Hans", "代理", Setting.Proxy),
            Triple("en", "community", Setting.TelegramChannel), Triple("en", "news", Setting.TelegramChannel), Triple("en", "Telegram", Setting.TelegramChannel),
            Triple("es", "comunidad", Setting.TelegramChannel), Triple("pt", "noticias", Setting.TelegramChannel), Triple("zh-Hans", "社区", Setting.TelegramChannel), Triple("ar", "اخبار", Setting.TelegramChannel),
            Triple("ar", "بطاريه", Setting.BatteryOptimisation), Triple("ar", "لغه", Setting.Language),
        ).forEach { (language, typed, setting) ->
            val hits = SettingsSearch(settingEntries(res(language), SettingsUiState(loading = false))).find(typed)
            assertTrue(hits.any { it.title == res(language).getString(setting.title) }, "$language \"$typed\" finds ${hits.map { it.title }}")
        }
    }

    private fun id(name: String) = res.getIdentifier(name, "string", ApplicationProvider.getApplicationContext<Context>().packageName).takeIf { it != 0 } ?: R.string::class.java.getField(name).getInt(null)

    private companion object {
        /** How far a row's title may be from its `Modifier.setting`, in characters. */
        const val NEAR = 260
        const val FIRST_HITS = 5
        val LANGUAGES = listOf("en", "es", "pt", "zh-Hans", "ar")

        /** Their row's title is a text that changes with the state, or their place is the heading above them. */
        val SAID_NEARBY = setOf(Setting.MemoryApproval)

        /** Files whose rows aren't Settings' own: what was found out, steps of a task, and the search itself. */
        val NOT_SETTINGS = setOf(
            "PrivacyRows.kt", "PrivacySettings.kt", // the map of what leaves the phone: facts, each a link to its setting
            "ProviderDraftReview.kt", // a provider an agent proposed, to read before it is saved
            "ImportChatsUi.kt", "ImportChatsPage.kt", // the steps of an import
            "BackupPermissionsCard.kt", // what a chosen backup would bring back
            "ConnectionTestSection.kt", // how a test went
        )

        private const val HEADING = "a heading: its rows are found themselves"
        private const val STATE = "what a row says in one state; the row's section is found"
        private const val FACT = "a fact to read, in a section that is found"
        private const val STEP = "in a form or a section that is found"
        private const val CHOICE = "one of the values of a setting that is found"
        private const val FIELD = "a field of a form that is found by its row"
        private const val MODEL = "about one model on the phone: On-device models is found, and lists them"

        val ELSEWHERE = mapOf(
            "settings_about_leaves_section" to HEADING, "settings_about_reliability_section" to HEADING, "settings_about_setup_section" to HEADING, "settings_about_app_title" to FACT,
            "settings_agent_identity_section" to HEADING, "settings_agent_memory_section" to HEADING, "settings_agent_disclosure_section" to HEADING,
            "settings_agent_long_chats_section" to HEADING, "settings_agent_helpers_section" to HEADING,
            "settings_lock_section" to HEADING, "settings_appearance_colours_section" to HEADING, "settings_appearance_start_section" to HEADING,
            "settings_auto_backup_section" to HEADING, "settings_auto_backup_last" to FACT, "settings_auto_backup_now" to STEP,
            "settings_automation_title" to HEADING, "settings_automation_assistant_section" to HEADING,
            "settings_backup_recovery_section" to STATE, "settings_backup_recovery_title" to STATE, "settings_backup_section" to HEADING, "settings_backup_restore_section" to HEADING, "settings_backup_made" to STEP,
            "settings_battery_now_title" to FACT, "settings_battery_background_section" to HEADING, "settings_battery_hot_section" to HEADING,
            "settings_battery_tasks_section" to HEADING, "settings_battery_downloads_section" to HEADING,
            "settings_chatgpt_manage_usage" to STEP, "settings_chatgpt_sign_out" to STEP,
            "settings_diagnostics_tools_section" to HEADING, "settings_diagnostics_battery_section" to HEADING, "settings_diagnostics_share_row_title" to STEP,
            "settings_diagnostics_clear" to STEP, "settings_diagnostics_memory_title" to FACT,
            "settings_extras_chat_section" to HEADING, "settings_extras_option_automatic_title" to STEP, "settings_extras_helper_same" to STEP, "settings_helper_prompt_placeholders" to STEP,
            "settings_integrations_connectors_section" to HEADING, "settings_models_details_section" to HEADING, "settings_models_phone_section" to HEADING, "settings_models_backup_add" to STEP,
            "settings_network_cert_trust_all" to STEP, "settings_voice_own_section" to HEADING, "settings_voice_phone_title" to STEP, "settings_voice_own_provider" to STEP, "settings_voice_own_add" to STEP,
            "settings_voice_mode_section" to HEADING, "settings_voice_language_phone_title" to STEP, "settings_voice_language_app_title" to STEP,
            "settings_permissions_remembered_empty_title" to STATE,
            "settings_phone_checking" to STATE, "settings_phone_allow_title" to STATE, "settings_phone_off_title" to STATE, "settings_phone_none_title" to STATE,
            "settings_phone_reminders_section" to HEADING, "settings_phone_text_section" to HEADING,
            "settings_fields_add" to STEP, "settings_fields_preview" to STEP, "settings_pnet_title" to STEP, "settings_pnet_header_add" to STEP, "settings_pnet_override_switch" to STEP,
            "settings_pnet_proxy_section" to STEP, "settings_pnet_certs_section" to STEP, "settings_pnet_connection_section" to HEADING,
            "settings_logins_section" to HEADING, "settings_selftest_checks_section" to STATE, "settings_selftest_getting_ready" to STATE, "settings_selftest_providers_section" to HEADING,
            "settings_updates_by_store" to FACT, "settings_updates_store_check" to STEP, "settings_updates_check_title" to STEP, "settings_updates_check_now" to STEP, "settings_updates_whats_new" to STEP,
            "settings_agent_disclosure_name" to FIELD, "settings_auto_backup_daily" to CHOICE, "settings_auto_backup_weekly" to CHOICE,
            "settings_automation_developers_permission" to FACT, "settings_automation_developers_intents" to FACT,
            "settings_backup_password_label" to FIELD, "settings_backup_password_again" to FIELD, "settings_backup_open_password" to FIELD,
            "settings_chatgpt_account" to FIELD, "settings_integrations_key_saved" to FIELD,
            "settings_models_name" to FIELD, "settings_models_api_key_saved" to FIELD, "settings_models_backup_keys_saved" to FIELD,
            "settings_models_effort_default" to CHOICE, "settings_models_effort_low" to CHOICE, "settings_models_effort_medium" to CHOICE,
            "settings_models_effort_high" to CHOICE, "settings_models_effort_xhigh" to CHOICE,
            "settings_network_proxy_address" to STATE, "settings_network_no_proxy" to STATE, "settings_network_use_proxy" to CHOICE,
            "settings_fields_json" to FIELD, "settings_pnet_proxy_default" to CHOICE, "settings_pnet_proxy_default_none" to CHOICE,
            "settings_pnet_proxy_none" to CHOICE, "settings_pnet_proxy_custom" to CHOICE, "settings_pnet_add_name" to FIELD, "settings_pnet_add_value" to FIELD,
            "settings_pnet_host" to FIELD, "settings_pnet_port" to FIELD, "settings_pnet_auth" to FIELD, "settings_pnet_username" to FIELD,
            "settings_pnet_username_saved" to FIELD, "settings_pnet_password" to FIELD, "settings_pnet_password_saved" to FIELD,
            "settings_logins_site" to FIELD, "settings_logins_username" to FIELD, "settings_logins_name" to FIELD,
            "settings_ssh_drop_off" to CHOICE, "settings_ssh_name" to FIELD, "settings_ssh_user" to FIELD, "settings_ssh_host_key" to FACT,
            "settings_ondevice_url_label" to FIELD, "settings_ondevice_search_order" to STEP,
        ) + listOf(
            "offer_reading", "offer_download", "offer_memory", "offer_parameters", "offer_quantisation", "offer_licence", "offer_file", "offer_sha256",
            "detail_on_phone", "detail_engine", "detail_files", "detail_details", "detail_listing", "detail_listing_failed", "detail_no_file",
            "detail_estimating", "detail_estimate_rough", "detail_new_chat", "detail_is_default", "detail_set_default", "detail_unload",
            "detail_benchmark_running", "detail_benchmark", "detail_delete", "detail_loaded", "detail_last_reply", "detail_benchmark_label",
            "detail_publisher", "detail_context", "tools", "detail_size", "detail_sha_verified", "detail_sha_unverified", "detail_source", "detail_model_card",
            "library_importing", "library_downloads", "library_get_started", "library_installed", "library_discover", "library_all_title", "library_none_title",
            "library_reading", "library_copying", "search_searching", "search_empty_title",
        ).associate { "settings_ondevice_$it" to MODEL }
    }
}
