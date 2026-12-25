package dev.locus.core.model

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TaskTriggerServerTest {
    private fun ntfy(url: String) = TaskTrigger(TriggerSource.NTFY, topicUrl = url)

    @Test
    fun `two topics are on the same server when scheme, host and port are the same`() {
        val home = ntfy("https://ntfy.example/alerts")
        assertTrue(home.sameServer(ntfy("https://NTFY.example:443/backups")))
        for (other in listOf("http://ntfy.example/alerts", "https://ntfy.example:8443/alerts", "https://ntfy.example.org/alerts", "")) {
            assertFalse(home.sameServer(ntfy(other)), other)
        }
    }
}
