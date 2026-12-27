package dev.locus.feature.chat.voice

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/** Locus's page in Android's settings, where a refused microphone can be allowed. */
internal fun openAppSettings(context: Context) {
    runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))) }
}

/** Android's page for speech recognition, else its settings. */
internal fun openSpeechSettings(context: Context) {
    runCatching { context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
        .onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) } }
}
