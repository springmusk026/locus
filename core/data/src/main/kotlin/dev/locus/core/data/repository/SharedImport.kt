package dev.locus.core.data.repository

import dev.locus.core.model.ForeignContent

/**
 * What another app may hand Locus through "Share". Shared files are copied with Locus's own
 * permissions, so a `file://` URI would let any app make Locus copy its private files (the database,
 * the vault's keyset) into the workspace, where the agent and the Files app can read them. Only
 * `content://` URIs from other apps' providers are taken; Locus's own providers are refused too.
 */
object SharedImport {
    /** The largest file a share may copy into the workspace. */
    const val MAX_BYTES: Long = 200L * 1024 * 1024

    /** Why [scheme]/[authority] can't be imported, or null when it can ([ForeignContent]). [ownPackage] is Locus's application id. */
    fun refusal(scheme: String?, authority: String?, ownPackage: String): String? = ForeignContent.refusal(scheme, authority, ownPackage)

    /** Fails once more than [MAX_BYTES] have been copied. */
    fun checkSize(copied: Long, max: Long = MAX_BYTES) {
        if (copied > max) throw SharedImportException("it's larger than ${max / (1024 * 1024)} MB")
    }
}

class SharedImportException(message: String) : Exception(message)
