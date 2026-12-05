package dev.locus.core.data.device

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * Whether "Locus" shows in other apps' text-selection menu (docs/design/everyday-tools.md). The entry is
 * the app's ProcessTextActivity; turning it off disables that component, so Android stops offering it.
 * Android keeps the state across restarts and updates, so Locus stores nothing of its own; a reinstall
 * or clearing Locus's data turns it back on.
 */
object TextSelectionMenu {
    /** The activity that handles ACTION_PROCESS_TEXT (app module); its class name doesn't follow the build's application id. */
    const val ACTIVITY = "dev.locus.ProcessTextActivity"

    fun component(context: Context) = ComponentName(context.packageName, ACTIVITY)

    /** On unless the user turned it off here (the manifest enables it). */
    fun isOn(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(component(context)) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED

    fun set(context: Context, on: Boolean) {
        val state = if (on) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        // DONT_KILL_APP: Settings is on screen while this changes.
        context.packageManager.setComponentEnabledSetting(component(context), state, PackageManager.DONT_KILL_APP)
    }
}
