package dev.locus.core.browser

import dev.locus.core.model.SiteOrigin

/**
 * Who opened a page's confirm() or prompt() (#569): the host of the frame that asked, and whether that
 * frame is another site embedded in the page (an ad, a widget), as Chrome says "An embedded page at
 * … says". Taken from the frame's own URL that WebView passes with the dialog, never from the active
 * tab's address, so a dialog from a background tab or a third-party frame isn't shown under the active
 * page's name. Pure, so each case is unit-tested (`DialogSourceTest`).
 */
object DialogSource {
    /** The source of a dialog from the frame at [frameUrl] in a tab showing [pageUrl]. */
    fun of(frameUrl: String?, pageUrl: String?): Pair<String, Boolean> {
        val page = SiteOrigin.of(pageUrl)
        val pageHost = page?.let(SiteOrigin::host).orEmpty()
        val frame = frameUrl?.trim().orEmpty()
        val origin = SiteOrigin.of(frame) ?: SiteOrigin.of(frame.removePrefix("blob:").takeIf { frame.startsWith("blob:") })
        return when {
            // The top document itself (WebView passes its URL, or none).
            frame.isEmpty() || frame == pageUrl?.trim() -> pageHost to false
            // about:blank and srcdoc frames run with the origin of whoever made them, which may be another
            // site's frame (an ad making a blank child to ask from): unknown, so never the page's name.
            frame.startsWith("about:") -> "" to true
            // data: and other opaque frames: another origin, and nothing to name it by.
            origin == null -> "" to true
            else -> SiteOrigin.host(origin) to (origin != page)
        }
    }

    /** Who is asking, in words for the model: "tab 2, an embedded page at ads.example". */
    fun describe(dialog: PendingDialog): String {
        val who = when {
            dialog.embedded && dialog.from.isNotEmpty() -> "an embedded page at ${dialog.from} (not the page itself)"
            dialog.embedded -> "an embedded page of unknown origin (not the page itself)"
            dialog.from.isNotEmpty() -> dialog.from
            else -> "the page"
        }
        return if (dialog.tab > 0) "tab ${dialog.tab}, $who" else who
    }
}
