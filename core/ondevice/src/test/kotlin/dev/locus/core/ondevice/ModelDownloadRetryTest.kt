package dev.locus.core.ondevice

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelDownloadRetryTest {
    @Test
    fun transientHttpStatusesAreRetried() {
        assertTrue(isRetryableModelHttpStatus(408))
        assertTrue(isRetryableModelHttpStatus(429))
        for (code in 500..599) assertTrue(isRetryableModelHttpStatus(code), "HTTP $code")
    }

    @Test
    fun permanentHttpStatusesAreNotRetried() {
        for (code in listOf(400, 401, 403, 404, 416)) {
            assertFalse(isRetryableModelHttpStatus(code), "HTTP $code")
        }
        assertFalse(isRetryableModelHttpStatus(200))
        assertFalse(isRetryableModelHttpStatus(206))
        assertFalse(isRetryableModelHttpStatus(302))
    }
}
