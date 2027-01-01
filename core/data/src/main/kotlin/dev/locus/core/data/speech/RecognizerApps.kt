package dev.locus.core.data.speech

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.speech.RecognitionService

/** A speech recognition app on this phone: [id] is its service as the setting keeps it, [name] the app's own. */
data class RecognizerApp(val id: String, val name: String, val packageName: String)

/**
 * The speech recognition apps voice mode and dictation can use (docs/design/voice-mode.md, "The app that listens"). Android
 * asks for this check before a service is named to `createSpeechRecognizer(Context, ComponentName)`. They are seen through
 * the app's `<queries>` for [RecognitionService].
 */
object RecognizerApps {
    private val service = Intent(RecognitionService.SERVICE_INTERFACE)

    /** Every one that is installed and lets other apps use it, by name. */
    fun installed(context: Context): List<RecognizerApp> {
        val pm = context.packageManager
        return pm.queryIntentServices(service, 0).mapNotNull { it.serviceInfo }.filter { it.exported }
            .map { RecognizerApp(ComponentName(it.packageName, it.name).flattenToShortString(), appName(pm, it.packageName) ?: it.packageName, it.packageName) }
            .distinctBy { it.id }.sortedBy { it.name.lowercase() }
    }

    /** The service of app [id]; null when it isn't installed (any more). */
    fun component(context: Context, id: String): ComponentName? =
        installed(context).firstOrNull { it.id == id }?.let { ComponentName.unflattenFromString(it.id) }

    /** What the user knows recognizer [id] by; blank: the phone's default one, when Android says which it is. */
    fun name(context: Context, id: String): String? {
        val pm = context.packageManager
        val flat = id.ifBlank { Settings.Secure.getString(context.contentResolver, "voice_recognition_service") }
        val chosen = flat?.let(ComponentName::unflattenFromString)?.packageName
        return (chosen ?: pm.queryIntentServices(service, PackageManager.MATCH_DEFAULT_ONLY).firstOrNull()?.serviceInfo?.packageName)?.let { appName(pm, it) }
    }

    private fun appName(pm: PackageManager, packageName: String): String? =
        runCatching { pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString() }.getOrNull()
}
