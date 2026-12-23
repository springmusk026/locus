package dev.locus

import android.content.Intent

/**
 * Actions MainActivity takes from Locus's own ways in (docs/design/android-bridge.md): the static
 * launcher shortcuts (res/xml/shortcuts.xml, which repeats these strings) and the quick settings tile.
 * They only open screens; none of them sends or runs anything.
 */
object LaunchActions {
    const val NEW_CHAT = "dev.locus.action.NEW_CHAT"
    const val VOICE = "dev.locus.action.VOICE"

    /**
     * The way in for [VOICE]: an alias of MainActivity that isn't exported, so only Locus (its tile) and Android
     * opening Locus's own shortcut reach it.
     */
    const val VOICE_ENTRY = "dev.locus.VoiceEntry"

    const val WORKSPACE = "dev.locus.action.WORKSPACE"

    /** Home with the ask bar focused (the tile). */
    const val ASK = "dev.locus.action.ASK"

    /** Settings → About & privacy, from the "Update available" notification (docs/design/updates.md). */
    const val UPDATES = dev.locus.core.data.updates.UpdateLinks.ACTION_OPEN

    /** Insights, from the usage widget (docs/design/android-bridge.md). */
    const val INSIGHTS = "dev.locus.action.INSIGHTS"

    /** Usage & limits, from the usage widget (docs/design/usage-limits.md). */
    const val USAGE_LIMITS = "dev.locus.action.USAGE_LIMITS"

    /** Settings → Models, from the text-selection sheet when no model is set up (docs/design/everyday-tools.md). */
    const val MODELS = "dev.locus.action.MODELS"

    /** Home, where Needs you is, from the Needs you widget's header (docs/design/needs-you.md, "The widget"). */
    const val NEEDS_YOU = "dev.locus.action.NEEDS_YOU"

    val ALL = setOf(NEW_CHAT, VOICE, WORKSPACE, ASK, UPDATES, INSIGHTS, USAGE_LIMITS, MODELS, NEEDS_YOU)

    /** [intent] as MainActivity takes it: [VOICE] that didn't come through [VOICE_ENTRY] opens a new chat, without voice mode. */
    fun accepted(intent: Intent): Intent = intent.apply {
        if (action == VOICE && component?.className != VOICE_ENTRY) action = NEW_CHAT
    }

    /**
     * The action to take for an intent's [action]: Android's assist gesture (Locus as the default digital
     * assistant, the AssistLocus alias) opens the ask bar like the tile. Its extras are never read.
     */
    fun resolve(action: String?): String? = when (action) {
        Intent.ACTION_ASSIST -> ASK
        in ALL -> action
        else -> null
    }
}
