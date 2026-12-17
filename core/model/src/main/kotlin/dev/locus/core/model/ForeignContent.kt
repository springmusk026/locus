package dev.locus.core.model

/**
 * Which addresses another app may hand Locus to read: Share, a paste, a keyboard's image, a drop. Locus
 * reads them with its own permissions, so a `file://` address would let any app make Locus copy its
 * private files (the database, the vault's keyset) into the workspace, where the agent and the Files
 * app can read them, and an address on one of Locus's own providers would do the same. Only `content://`
 * addresses on another app's provider are read.
 */
object ForeignContent {
    /** Why [scheme]/[authority] mustn't be read, or null when it may. [ownPackage] is Locus's application id. */
    fun refusal(scheme: String?, authority: String?, ownPackage: String): String? = when {
        !scheme.equals("content", ignoreCase = true) -> "only files shared from another app can be imported"
        authority.isNullOrBlank() -> "the link has no source app"
        authority.split(';').any { isOwn(it.trim(), ownPackage) } -> "it points into Locus itself"
        else -> null
    }

    private fun isOwn(authority: String, ownPackage: String): Boolean {
        val a = authority.substringAfterLast('@').lowercase() // content://user@authority
        val own = ownPackage.lowercase()
        return a == own || a.startsWith("$own.")
    }
}
