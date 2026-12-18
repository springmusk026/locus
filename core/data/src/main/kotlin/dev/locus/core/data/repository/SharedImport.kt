package dev.locus.core.data.repository

import dev.locus.core.data.R
import dev.locus.core.linux.EngineText
import dev.locus.core.linux.EngineTextError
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

    /** What a file couldn't be read says, in English. */
    const val UNREADABLE = "it couldn't be read"

    /** Why [scheme]/[authority] can't be imported, or null when it can ([ForeignContent]). [ownPackage] is Locus's application id. */
    fun refusal(scheme: String?, authority: String?, ownPackage: String): String? = ForeignContent.refusal(scheme, authority, ownPackage)

    /** Fails once more than [MAX_BYTES] have been copied. */
    fun checkSize(copied: Long, max: Long = MAX_BYTES) {
        val mb = max / (1024 * 1024)
        if (copied > max) throw SharedImportException("it's larger than $mb MB", EngineText.Res(R.string.data_share_too_large, mb))
    }

    /** [english], one of the reasons above, in the app's language; any other (the system's own words) as it is. */
    fun reasonText(english: String): EngineText = REASONS[english]?.let { EngineText.Res(it) } ?: EngineText.Plain(english)

    private val REASONS = mapOf(
        ForeignContent.NOT_CONTENT to R.string.data_share_only_other_apps,
        ForeignContent.NO_AUTHORITY to R.string.data_share_no_source,
        ForeignContent.OWN to R.string.data_share_into_locus,
        UNREADABLE to R.string.data_share_unreadable,
    )
}

/** Why a shared file wasn't imported: [message] in English (logs), [text] for the screen. */
class SharedImportException(message: String, override val text: EngineText = SharedImport.reasonText(message)) : Exception(message), EngineTextError
