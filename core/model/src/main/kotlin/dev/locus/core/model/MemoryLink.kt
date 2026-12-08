package dev.locus.core.model

/**
 * Where Library → Memory opens when a chat's "Noted" row says Edit (docs/design/learning.md): About you, or one
 * note by its key, the project's id (empty for general memory), "/" and the topic.
 */
object MemoryLink {
    const val PROFILE = "about-you"

    /** The reserved memory topic for the user's profile, "About you" (LearnedProfile in core/agent). */
    const val PROFILE_TOPIC = "learned profile"

    /** Whether a memory tool's topic names the profile, however the model spelled it ("Learned Profile", "learned-profile"). */
    fun isProfileTopic(topic: String?): Boolean =
        topic != null && topic.trim().lowercase(java.util.Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), "-").trim('-') == "learned-profile"

    fun note(projectId: String?, topic: String): String = "${projectId.orEmpty()}/$topic"
}
