package dev.locus.feature.settings

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.model.SettingsDestination

/** The pages inside Settings: what each is called, everywhere, its icon, and the page it is opened from. */
internal enum class SettingsPage(@param:StringRes val title: Int, val icon: ImageVector, val parent: SettingsPage? = null) {
    Hub(R.string.settings_hub_title, LocusIcons.Settings),
    Models(R.string.settings_models_title, LocusIcons.Sparkle, Hub),
    Extras(R.string.settings_extras_title, LocusIcons.Chats, Models),
    Network(R.string.settings_network_title, LocusIcons.Globe, Models),
    Agent(R.string.settings_agent_title, LocusIcons.Note, Hub),
    Permissions(R.string.settings_permissions_title, LocusIcons.Shield, Hub),
    Voice(R.string.settings_voice_title, LocusIcons.Mic, Hub),
    Battery(R.string.settings_battery_title, LocusIcons.Gauge, Hub),
    Phone(R.string.settings_phone_title, LocusIcons.Phone, Hub),
    Integrations(R.string.settings_integrations_title, LocusIcons.Plug, Hub),
    Ssh(R.string.settings_ssh_title, LocusIcons.Server, Hub),
    Logins(R.string.settings_logins_title, LocusIcons.Key, Hub),
    Appearance(R.string.settings_appearance_title, LocusIcons.Contrast, Hub),
    Backup(R.string.settings_backup_title, LocusIcons.Restore, Hub),
    ImportChats(R.string.settings_import_title, LocusIcons.Import, Backup),
    About(R.string.settings_about_title, LocusIcons.Info, Hub),
    Privacy(R.string.settings_privacy_title, LocusIcons.Shield, About),
    Diagnostics(R.string.settings_diagnostics_title, LocusIcons.Tool, About),
    SelfTest(R.string.settings_selftest_title, LocusIcons.Check, Diagnostics),
    Storage(R.string.settings_storage_title, LocusIcons.Folder, Diagnostics),
}

/**
 * The page a link to [destination] opens; the hub for none. On-device models is a screen of its own (the app routes links to
 * it there), so a Settings route that names it opens Models, its parent. Automation is part of Phone ([settingFor]).
 */
internal fun settingsPageFor(destination: SettingsDestination?): SettingsPage = when (destination) {
    null -> SettingsPage.Hub
    SettingsDestination.OnDeviceModels -> SettingsPage.Models
    SettingsDestination.Automation -> SettingsPage.Phone
    else -> SettingsPage.entries.firstOrNull { it.name == destination.name } ?: SettingsPage.Hub
}

/** The place on its page a link to [destination] is about, when the page holds more than that. */
internal fun settingFor(destination: SettingsDestination?): Setting? = when (destination) {
    SettingsDestination.Automation -> Setting.Automation
    SettingsDestination.OnDeviceModels -> Setting.OnDeviceModels
    else -> null
}

/**
 * Where back goes from [page] when Settings opened on [start]: null leaves Settings. A page a link opened goes back to the
 * link's screen, not to a hub the user never saw; any other goes to the page it's opened from. Used when [SettingsTrail] has
 * nothing before the page.
 */
internal fun settingsBack(page: SettingsPage, start: SettingsPage): SettingsPage? = page.parent.takeIf { page != start }

/**
 * The pages opened inside Settings, oldest first, so back returns to the page a row was tapped on (the
 * privacy map's rows open other pages, and back from them comes back to the map).
 */
internal object SettingsTrail {
    /** [trail] with [page] opened. A page already on it cuts the trail back to it, so it never loops. */
    fun open(trail: List<SettingsPage>, page: SettingsPage): List<SettingsPage> {
        val at = trail.indexOf(page)
        return if (at >= 0) trail.subList(0, at + 1) else trail + page
    }

    /** The trail after back, or null when back leaves Settings. Settings opened on [start]. */
    fun back(trail: List<SettingsPage>, start: SettingsPage): List<SettingsPage>? =
        if (trail.size > 1) trail.dropLast(1) else settingsBack(trail.last(), start)?.let(::listOf)

    /** How deep [page] is, for which way the pages move: its place on the [trail]; back leads [under] it, and a page left is over it. */
    fun depth(trail: List<SettingsPage>, under: List<SettingsPage>?, page: SettingsPage): Int = when {
        page in trail -> trail.indexOf(page)
        page == under?.last() -> -1
        else -> trail.size
    }

    fun save(trail: List<SettingsPage>): String = trail.joinToString(",") { it.name }

    fun restore(saved: String): List<SettingsPage> = saved.split(',').mapNotNull { n -> SettingsPage.entries.firstOrNull { it.name == n } }
}
