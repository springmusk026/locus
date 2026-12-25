package dev.locus

import android.content.Context
import android.content.pm.PackageManager
import dev.locus.core.data.automation.AccessDecision
import dev.locus.core.data.automation.AppSigner
import dev.locus.core.data.automation.AutomationAccess
import dev.locus.core.data.automation.AutomationContract
import dev.locus.core.data.automation.Caller
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.model.AppSettings

/** Who asks for an automation and what they may do: Android's facts about the app and the user's saved answer for it. */
internal class AutomationCallers(private val app: Context, private val settings: SettingsRepository) {
    /** The app [pkg] with its name; null: Android doesn't say who asks. */
    fun of(pkg: String?) = Caller(pkg, pkg?.let(::labelOf))

    suspend fun decide(caller: Caller): AccessDecision {
        val pkg = caller.packageName
        val current = settings.current()
        val permission = AutomationContract.permission(app.packageName)
        return AutomationAccess.decide(
            enabled = current.automationEnabled,
            caller = caller,
            permissionIsOurs = permissionIsOurs(permission),
            holdsPermission = pkg != null && app.packageManager.checkPermission(permission, pkg) == PackageManager.PERMISSION_GRANTED,
            remembered = pkg?.let { remembered(it, current) },
            ownPackage = app.packageName,
        )
    }

    /** The user's saved answer for [pkg]. An "always" from before signers were saved is tied to the app as it is signed now. */
    private suspend fun remembered(pkg: String, current: AppSettings): Boolean? {
        val signer = AppSigner.of(app.packageManager, pkg)
        val saved = current.automationSigners[pkg]
        val answer = AutomationAccess.remembered(current.automationCallers[pkg], saved, signer)
        if (answer == true && saved == null && signer != null) settings.setAutomationCaller(pkg, true, signer.current)
        return answer
    }

    private fun permissionIsOurs(permission: String): Boolean = try {
        app.packageManager.getPermissionInfo(permission, 0).packageName == app.packageName
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun labelOf(pkg: String): String? = try {
        app.packageManager.getApplicationLabel(app.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}
