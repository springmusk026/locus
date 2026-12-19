package dev.locus.core.llm

import io.ktor.util.AttributeKey

/**
 * Marks a request made on a provider's client that isn't for the provider: Google's token endpoint, where a
 * service-account key mints Vertex tokens ([GoogleServiceAccount.accessToken]). The plugin that adds a provider's extra
 * headers (core/data's ProviderHeaders) leaves such a request alone, so a header meant for the provider, such as a
 * gateway's `Authorization`, never goes anywhere else. The provider's proxy and trusted CAs still apply.
 */
val NoProviderHeaders: AttributeKey<Unit> = AttributeKey("LocusNoProviderHeaders")
