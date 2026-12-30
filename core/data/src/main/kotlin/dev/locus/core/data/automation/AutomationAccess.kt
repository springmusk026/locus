package dev.locus.core.data.automation

import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import androidx.annotation.RequiresApi
import java.security.MessageDigest

/**
 * Who is asking, as far as Android can tell. [packageName] is only ever one Android supplied (the
 * caller of startActivityForResult, or a launch with shared identity), never one the caller wrote into
 * the intent, and never the result PendingIntent's creator. Null: Android didn't say.
 */
data class Caller(val packageName: String?, val label: String?) {
    val verified: Boolean get() = packageName != null

    /** How the caller is named to the user and the model. */
    val shown: String get() = label?.takeIf { it.isNotBlank() }?.let { l -> packageName?.let { "$l ($it)" } ?: l } ?: packageName ?: "an app Android didn't name"
}

/** What Locus does with a request (docs/design/android-bridge.md, "Who may ask"). */
sealed interface AccessDecision {
    /** Runs without asking: a named app the user allowed. */
    data object Run : AccessDecision

    /** The user confirms this request in Locus first (with "always allow" when the app is named). */
    data object Confirm : AccessDecision

    /** Automation is off in Settings; the sheet offers to turn it on, then confirms the request. */
    data object Off : AccessDecision

    /** Refused without asking anyone. */
    data class Refuse(val reason: String) : AccessDecision
}

/**
 * Who signed an installed app: [current] is its signer now, [past] the ones it proved it had before (key rotation).
 * Several signers at once are one [current] with no past, as Android treats them.
 */
data class AppSigner(val current: String, val past: Set<String> = emptySet()) {
    /** Whether an app saved with [signer] is still the same app. */
    fun continues(signer: String): Boolean = signer == current || signer in past

    companion object {
        /** [pkg]'s signer, or null when Android doesn't show Locus that app. */
        fun of(packages: PackageManager, pkg: String): AppSigner? = runCatching {
            // Oldest first, the current one last; several at once have no history.
            val history = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) history(packages, pkg) else null
            if (history != null) AppSigner(history.last(), history.dropLast(1).toSet()) else all(packages, pkg)
        }.getOrNull()

        @RequiresApi(Build.VERSION_CODES.P)
        private fun history(packages: PackageManager, pkg: String): List<String>? =
            packages.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
                ?.takeIf { !it.hasMultipleSigners() }?.signingCertificateHistory?.map(::digest)?.takeIf { it.isNotEmpty() }

        /** Every certificate [pkg] is signed with, as one signer: what there is below Android 9, and for several signers. */
        @Suppress("DEPRECATION")
        @SuppressLint("PackageManagerGetSignatures") // All of them are compared, never just one.
        private fun all(packages: PackageManager, pkg: String): AppSigner? =
            packages.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures
                ?.takeIf { it.isNotEmpty() }?.map(::digest)?.sorted()?.let { AppSigner(it.joinToString("+")) }

        private fun digest(certificate: Signature): String =
            MessageDigest.getInstance("SHA-256").digest(certificate.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

object AutomationAccess {
    /**
     * The user's saved answer for an app, as far as it still counts. "Never" ([allowed] false) always does. "Always"
     * does while the app is signed as when it was given ([savedSigner]); another app under the same name is asked
     * about again. An answer from before signers were saved counts, and the activity adds the signer then.
     */
    fun remembered(allowed: Boolean?, savedSigner: String?, signer: AppSigner?): Boolean? = when {
        allowed != true || savedSigner == null -> allowed
        else -> true.takeIf { signer?.continues(savedSigner) == true }
    }

    /**
     * Which package Android vouches for as the caller: the activity's caller (startActivityForResult), or
     * a launch with shared identity (API 34+). Never the creator of the result PendingIntent: Android
     * says who made it, not who handed it over, and any app holding a mutable PendingIntent of a trusted
     * app could pass it along. Null: the caller is unknown, so it's confirmed every time and can't be
     * allowed always.
     */
    fun identify(callingPackage: String?, launchedFromPackage: String?): String? = callingPackage ?: launchedFromPackage

    /**
     * Whether the result PendingIntent made by [creator] may be sent to. It only decides where the result
     * goes: with a named [caller], only its own; with an unknown caller (the user confirmed the request),
     * back to whoever made it, since a PendingIntent only ever reaches its creator's target.
     */
    fun resultTarget(caller: String?, creator: String?): Boolean = creator != null && (caller == null || creator == caller)

    /**
     * The decision for one request.
     * - [permissionIsOurs]: Locus defined [AutomationContract.PERMISSION] (another app that defined it
     *   first could have made it a normal permission anyone gets, so then nothing runs).
     * - [holdsPermission]: the named caller was granted the permission (the user did that in Android's settings).
     * - [remembered]: the user's saved answer for the caller ([dev.locus.core.model.AppSettings.automationCallers]).
     */
    fun decide(
        enabled: Boolean,
        caller: Caller,
        permissionIsOurs: Boolean,
        holdsPermission: Boolean,
        remembered: Boolean?,
        ownPackage: String,
    ): AccessDecision = when {
        !permissionIsOurs -> AccessDecision.Refuse("Another app has defined Locus's automation permission, so Locus won't take requests until that app is removed.")
        caller.packageName == ownPackage -> AccessDecision.Refuse("Locus doesn't take automation requests from itself.")
        remembered == false -> AccessDecision.Refuse("You chose never to let ${caller.shown} start Locus tasks (Settings → Phone and automation → Automation).")
        !enabled -> AccessDecision.Off
        caller.verified && (remembered == true || holdsPermission) -> AccessDecision.Run
        else -> AccessDecision.Confirm
    }
}
