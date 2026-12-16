package dev.locus.core.ondevice

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class DownloadNotificationIdsTest {
    @Test
    fun `two downloads at once never share a notification`() {
        val ids = OnDeviceCatalog.models.map { DownloadNotificationIds.liteRt(it.id) }
        assertEquals(ids.size, ids.toSet().size, "every on-device model has its own download notification")
        assertNotEquals(DownloadNotificationIds.liteRt("a"), DownloadNotificationIds.liteRt("b"))
        // 5,000 downloads: the old low-12-bit ids (4,096 of them) had to collide here.
        val gguf = (0 until 5_000).map { DownloadNotificationIds.gguf("dl-$it") }
        assertEquals(gguf.size, gguf.toSet().size)
        assertNotEquals(DownloadNotificationIds.gguf("x"), DownloadNotificationIds.liteRt("x"), "a GGUF and a LiteRT download of the same name differ")
    }

    @Test
    fun `the same download keeps its notification across progress updates`() {
        assertEquals(DownloadNotificationIds.gguf("dl-1"), DownloadNotificationIds.gguf("dl-1"))
        assertEquals(DownloadNotificationIds.liteRt("gemma"), DownloadNotificationIds.liteRt("gemma"))
    }
}
