package dev.locus.feature.settings

import dev.locus.core.designsystem.UiText
import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.LocalNetwork
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.SiteOrigin

/**
 * Whether the provider editor may load the model list by itself, which sends the key to [address]: only while the
 * address is on the server the provider was opened with ([opened]: the saved one, or the preset's), confirmed and not
 * plain http to a public address. Anything else is an address being typed, so the user says when it's finished
 * (Load models). A ChatGPT provider's address is fixed, and Claude on Bedrock or Vertex has a built-in list.
 */
internal fun loadsModelsByItself(opened: ProviderConfig, address: String): Boolean {
    val sendsNoKey = opened.signsIn || (opened.format == ApiFormat.ANTHROPIC_MESSAGES && AnthropicCloud.parse(address) != null)
    // Null for an address with a user name or password in it, or one that can't be read.
    val origin = SiteOrigin.of(address)
    val sameServer = origin != null && origin == SiteOrigin.of(opened.baseUrl)
    return !opened.addressUnconfirmed && (sendsNoKey || (sameServer && LocalNetwork.cleartextWarning(address) == null))
}

/** What the editor says about a provider whose address the user hasn't confirmed yet; null for any other. */
internal fun unconfirmedNote(provider: ProviderConfig): UiText? = when {
    !provider.addressUnconfirmed -> null
    provider.signsIn -> UiText.Res(R.string.settings_models_signin_unconfirmed)
    provider.requiresKey -> UiText.Res(R.string.settings_models_address_changed)
    else -> UiText.Res(R.string.settings_models_address_changed_no_key)
}
