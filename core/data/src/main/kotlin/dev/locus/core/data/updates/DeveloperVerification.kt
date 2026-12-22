package dev.locus.core.data.updates

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build

/**
 * What Android said about Google's developer verification in an install result
 * ([PackageInstaller.EXTRA_DEVELOPER_VERIFICATION_FAILURE_REASON], API 36.1).
 */
enum class DeveloperVerification {
    /** Android 36.1 or newer, and no reason given: verification didn't stop the install, so an abort is a cancel. */
    NotReported,

    /** Older Android, which never gives a reason: an abort may be a cancel or a blocked install. */
    CannotTell,

    /** Android couldn't confirm the developer, or the developer is blocked. */
    Blocked,

    /** Android needed a connection to check the developer and had none. */
    NoNetwork,

    /** Verification failed and Android didn't say why, or gave a reason Locus doesn't know. */
    Unknown,
}

/**
 * Reads [result], the installer's commit result. [reported] is [androidReportsDeveloperVerification].
 * The extra is there only when verification failed, and its UNKNOWN reason is 0, so its presence is what counts.
 */
@SuppressLint("InlinedApi")
internal fun developerVerification(result: Intent, reported: Boolean): DeveloperVerification = when {
    // The constants are copied into Locus at compile time, and only read where Android has them.
    !reported -> DeveloperVerification.CannotTell
    !result.hasExtra(PackageInstaller.EXTRA_DEVELOPER_VERIFICATION_FAILURE_REASON) -> DeveloperVerification.NotReported
    else -> when (result.getIntExtra(PackageInstaller.EXTRA_DEVELOPER_VERIFICATION_FAILURE_REASON, PackageInstaller.DEVELOPER_VERIFICATION_FAILED_REASON_UNKNOWN)) {
        PackageInstaller.DEVELOPER_VERIFICATION_FAILED_REASON_DEVELOPER_BLOCKED -> DeveloperVerification.Blocked
        PackageInstaller.DEVELOPER_VERIFICATION_FAILED_REASON_NETWORK_UNAVAILABLE -> DeveloperVerification.NoNetwork
        else -> DeveloperVerification.Unknown
    }
}

/** Whether this Android (36.1 or newer) puts the verification reason in install results. */
internal fun androidReportsDeveloperVerification(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1
