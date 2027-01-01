package dev.locus.feature.chat

import dev.locus.core.data.repository.Leftover
import dev.locus.core.screenshot.ScreenshotTest
import org.junit.Test

/** What a chat left behind (docs/design/leftovers.md): the list, nothing left, one being removed, and what can go wrong. */
class LeftoversScreenshots : ScreenshotTest() {
    private val note = Leftover(Leftover.Kind.NOTE, "home-server", "home server", "Runs in the hall, reachable as hall.local")
    private val items = listOf(
        note,
        Leftover(Leftover.Kind.TASK, "t", "Morning news", "Read the three newspapers I like and tell me what changed since yesterday", readOutside = true),
        Leftover(Leftover.Kind.FOLLOW_UP, "f", "See if the parcel has arrived", "Look up the parcel; news is a new status"),
        Leftover(Leftover.Kind.CONNECTOR, "shop", "Shop prices", "https://shop.example/api", waiting = true, readOutside = true),
        Leftover(Leftover.Kind.SERVICE, "web", "web", "python3 -m http.server 8000"),
    )

    @Test
    fun list() = snap("leftovers-list", heightDp = 900) { LeftoversSheet(LeftoversState(items), LeftoversActions()) }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "+ar")
    fun listArabic() = snap("leftovers-list-ar", heightDp = 900) { LeftoversSheet(LeftoversState(items), LeftoversActions()) }

    @Test
    fun empty() = snap("leftovers-empty", heightDp = 500) { LeftoversSheet(LeftoversState(emptyList()), LeftoversActions()) }

    @Test
    fun failed() = snap("leftovers-failed", heightDp = 500) { LeftoversSheet(LeftoversState(failed = true), LeftoversActions()) }

    @Test
    fun remove() = snap("leftovers-remove", heightDp = 600) { LeftoversSheet(LeftoversState(items, removing = note, removeFailed = true), LeftoversActions()) }
}
