package dev.locus.core.data.report

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Posts a report once, to the address built in, on the app's OkHttp client with redirects off: a 3xx
 * is returned as its status (so the report fails) and is never followed, so a report can't be moved
 * to another host or downgraded to plain HTTP (docs/design/report-reply.md).
 */
class OkHttpReportTransport(shared: OkHttpClient, timeoutMs: Long = TIMEOUT_MS) : ReportTransport {
    private val client = shared.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .build()

    override suspend fun post(url: String, json: String): Int = runInterruptible(Dispatchers.IO) {
        val request = Request.Builder().url(url).post(json.toRequestBody(JSON)).build()
        client.newCall(request).execute().use { it.code }
    }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
        const val TIMEOUT_MS = 20_000L
    }
}
