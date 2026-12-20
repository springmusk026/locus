package dev.locus.core.data.auth

/** What checking a saved provider's key for free found ([ProviderAccess.checkKey]); a refusal or no answer is thrown. */
sealed interface KeyCheck {
    /** The provider answered with its model list, [models] long: the key works. */
    data class Listed(val models: Int) : KeyCheck

    /**
     * Nothing was asked: Claude on Bedrock or Vertex has no free request to check the credential with (neither serves
     * the Models API, and Locus's list there is the documented ids), so only a request to the model, Test connection,
     * says whether it works (#676).
     */
    data object NotChecked : KeyCheck
}
