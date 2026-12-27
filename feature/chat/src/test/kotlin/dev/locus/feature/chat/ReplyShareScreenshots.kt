package dev.locus.feature.chat

import dev.locus.core.screenshot.ScreenshotTest
import org.junit.Test

/** Share one reply as a picture: the card, and the sheet for a reply that fits and one that is too long. */
class ReplyShareScreenshots : ScreenshotTest() {
    private val reply = """
        |## Caching plan
        |
        |Use a **small disk cache** and keep `maxEntries` low. Details are in the notes below.
        |
        |- Read through the cache
        |- Write behind on idle
        |- Evict by age
        |
        |```kotlin
        |val cache = DiskCache.Builder(context).maxSizeBytes(64L * 1024 * 1024).evictionPolicy(EvictionPolicy.LeastRecentlyUsed).build()
        |```
        |
        || Name | Size | Age | Hits | Misses |
        || --- | --- | --- | --- | --- |
        || images | 24 MB | 3 d | 1200 | 40 |
        || json | 2 MB | 1 d | 800 | 12 |
        |
        |![Chart of hits](https://example.com/chart.png)
        |
        |```mermaid
        |graph TD
        |  A[Request] --> B{Cached?}
        |  B -->|yes| C[Serve]
        |  B -->|no| D[Fetch]
        |```
    """.trimMargin()

    @Test
    fun card() = snap("reply-share-card", heightDp = 1400) { ReplyShareCard(reply) }

    @Test
    fun sheet() = snap("sheet-reply-share-image", heightDp = 900) { ShareReplyImageSheet(reply, onDismiss = {}) }

    @Test
    fun tooLong() = snap("sheet-reply-share-too-long", heightDp = 500) {
        ShareReplyImageSheet("A long paragraph of words. ".repeat(500), onDismiss = {})
    }

    @Test
    fun keysUnread() = snap("sheet-reply-share-keys-unread", heightDp = 900) {
        ShareReplyImageSheet(reply, onDismiss = {}, readScrub = { dev.locus.core.data.export.ShareScrub(ChatExport.PATTERNS_ONLY, keysRead = false) })
    }
}
