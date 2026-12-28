package dev.locus.core.data.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.sse.SSE
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Redirects for remote MCP connections (docs/design/mcp-connectors.md, "Redirects"). OkHttp follows a
 * redirect to any host and drops only `Authorization` on the way, so a connector's own key header
 * (`x-api-key`, `X-Goog-Api-Key`, …) would go wherever the server, or an open redirect on its path,
 * pointed (#539). Here OkHttp and Ktor follow nothing; this interceptor follows a redirect itself only
 * within the request's origin (scheme, host and port), the one the key was saved for, or from http to
 * https on the same host, and refuses the rest with an error that names where it was sent.
 */
internal class SameOriginRedirects(private val maxHops: Int = MAX_HOPS) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        val origin = origin(request.url)
        var response = chain.proceed(request)
        var hops = 0
        while (response.code in REDIRECTS) {
            val location = response.header("Location") ?: return response
            val next = request.url.resolve(location)
            val refusal = when {
                next == null -> "${request.url.host} redirected to an address Locus can't read"
                origin(next) != origin && !upgrade(request.url, next) -> "${request.url.host} redirected to ${next.scheme}://${next.host}, and Locus only talks to the address the connector was saved for, so its key wasn't sent there"
                hops >= maxHops -> "${request.url.host} redirected more than $maxHops times"
                response.code !in KEEP_METHOD && request.method != "GET" && request.method != "HEAD" -> "${request.url.host} redirected a ${request.method} with HTTP ${response.code}, which would drop the request"
                else -> null
            }
            response.close()
            if (refusal != null || next == null) throw IOException(refusal)
            hops++
            request = request.newBuilder().url(next).build()
            response = chain.proceed(request)
        }
        return response
    }

    private companion object {
        const val MAX_HOPS = 5
        val REDIRECTS = setOf(301, 302, 303, 307, 308)

        /** These keep the method and body; 301, 302 and 303 turn a request into a GET. */
        val KEEP_METHOD = setOf(307, 308)

        fun origin(url: HttpUrl) = Triple(url.scheme, url.host, url.port)

        /** The same host moving a plain-http server to https on its default port: only safer for the key. */
        fun upgrade(from: HttpUrl, to: HttpUrl) = from.scheme == "http" && to.scheme == "https" && to.host == from.host && to.port == HTTPS_PORT

        const val HTTPS_PORT = 443
    }
}

/**
 * Adds a key sent as an address parameter while the request goes out, on every hop [SameOriginRedirects] follows and in
 * place of a parameter of the same name, as `connector_call` does. The request says which with [header], which is taken
 * out here: it never leaves the phone.
 */
internal class KeyInAddress : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val sent = request.header(HEADER) ?: return chain.proceed(request)
        val url = request.url.newBuilder()
            .setQueryParameter(sent.substringBefore('='), URLDecoder.decode(sent.substringAfter('='), "UTF-8"))
            .build()
        return chain.proceed(request.newBuilder().url(url).removeHeader(HEADER).build())
    }

    companion object {
        private const val HEADER = "Locus-Key-Parameter"

        /** The header that asks for the parameter [name] with [value]; encoded, as a header takes only plain characters. */
        fun header(name: String, value: String): Pair<String, String> = HEADER to "$name=${URLEncoder.encode(value, "UTF-8")}"
    }
}

/**
 * The Ktor client remote MCP connections use (the transport needs Ktor's SSE plugin), over [okHttp]:
 * newBuilder() shares its connection pool and dispatcher. Redirects are off in both layers and followed
 * only within the origin ([SameOriginRedirects]). Each reply is capped ([ReplyCap]: 24 MB, or 24 MB per event of
 * an event stream). A server's event stream may stay quiet for minutes between notifications, hence the read timeout.
 */
private const val STREAM_READ_TIMEOUT_MINUTES = 5L

internal fun mcpHttpClient(okHttp: OkHttpClient, maxReply: Long = McpReplyCaps.MAX_BYTES): HttpClient = HttpClient(OkHttp) {
    install(SSE)
    followRedirects = false
    engine {
        preconfigured = okHttp.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            // First, so it wraps the reply that comes back after any redirect was followed.
            .addInterceptor(ReplyCap(maxReply))
            .addInterceptor(SameOriginRedirects())
            // Last, so each hop within the origin gets the key.
            .addInterceptor(KeyInAddress())
            .readTimeout(STREAM_READ_TIMEOUT_MINUTES, TimeUnit.MINUTES)
            .build()
    }
}
