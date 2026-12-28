package dev.locus.core.data.speech

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * Transient audio focus ([AudioFocusRequest]) for everything in Locus that is heard or listens: voice mode, dictation, a
 * reply read aloud, the own voice's sample and the workspace's players. Other apps' media pauses meanwhile, and so do
 * Locus's own sounds: each has a request of its own, so what plays longer pauses for what is played over it and goes on
 * after. A call takes focus away and gives it back when it ends. Android 15+ grants focus only to the top app or one with
 * a foreground service. Main thread only.
 */
class VoiceFocus(
    private val context: Context,
    /** A file's sound rather than speech. */
    media: Boolean = false,
    /**
     * Unplugged headphones are a loss for good, as Android asks of what plays on (ACTION_AUDIO_BECOMING_NOISY,
     * https://developer.android.com/media/platform/output): it shouldn't go on over the loudspeaker.
     */
    private val quietWhenUnplugged: Boolean = false,
    private val gained: () -> Unit = {},
    /** Focus is locked now (a call): [gained] comes when it ends. */
    private val delayed: (() -> Unit)? = null,
    private val lost: (transient: Boolean) -> Unit,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(if (media) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_ASSISTANT)
                .setContentType(if (media) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_SPEECH).build(),
        )
        .setWillPauseWhenDucked(true)
        // During a call focus is locked: the request is granted when the call ends (AUDIOFOCUS_GAIN).
        .setAcceptsDelayedFocusGain(true)
        .setOnAudioFocusChangeListener({ change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> lost(false)
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> lost(true)
                AudioManager.AUDIOFOCUS_GAIN -> gained()
                // A notification sound: speech isn't ducked by the system, and a ding isn't worth a pause.
                else -> Unit
            }
        }, Handler(Looper.getMainLooper()))
        .build()

    private var unplugged: BroadcastReceiver? = null

    /** Asks for focus; a call in progress is a loss until it ends. */
    fun request() {
        if (quietWhenUnplugged && unplugged == null) {
            unplugged = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = lost(false)
            }.also {
                ContextCompat.registerReceiver(context, it, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
            }
        }
        if (audio?.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) delayed?.invoke() ?: lost(true)
    }

    fun abandon() {
        val receiver = unplugged
        unplugged = null
        receiver?.let(context::unregisterReceiver)
        audio?.abandonAudioFocusRequest(request)
    }
}
