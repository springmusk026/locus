package dev.locus.core.data.store

/**
 * What this build carries for app-store policies (docs/research/google-play.md §5, §6, §9), from the app
 * module's BuildConfig (`-Plocus.reportUrl`, `-Plocus.privacyUrl`, `-Plocus.store=play`).
 *
 * - [reportUrl]: where Report on a reply posts; empty in GitHub and F-Droid builds, which only hide.
 * - [privacyUrl]: the privacy policy About & privacy links to; empty leaves the row out.
 * - [chatGptPlanOffered]: whether "ChatGPT (your plan)" is offered when adding a provider; false in the Play build.
 */
data class StoreBuild(
    val reportUrl: String = "",
    val privacyUrl: String = "",
    val chatGptPlanOffered: Boolean = true,
) {
    /** Reports are sent from this build. */
    val sendsReports: Boolean get() = reportUrl.isNotBlank()

    /** The host reports go to, for the privacy map; null when they aren't sent. */
    val reportHost: String? get() = reportUrl.takeIf { sendsReports }?.let { runCatching { java.net.URI(it).host }.getOrNull() }
}
