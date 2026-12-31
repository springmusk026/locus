package dev.locus.feature.chat

import kotlin.test.assertEquals
import org.junit.Test

/** Why a page couldn't be published, as the tools say it to the agent, put to the person: the reason stays whole. */
class PublishWordsTest {
    @Test
    fun `what the agent should ask is said to the person`() {
        assertEquals("Netlify rejected the token. Check it in Settings → Integrations → Netlify.", saidToThePerson("Netlify rejected the token. Ask the user to check it in Settings → Integrations → Netlify."))
        assertEquals("It may need a token; check it in Settings.", saidToThePerson("It may need a token; ask the user to check it in Settings."))
    }

    @Test
    fun `several accounts are still named`() = assertEquals(
        "The token can see several Cloudflare accounts (Home: 1a, Work: 2b). Add the account ID after the token in Settings → Integrations → Cloudflare.",
        saidToThePerson("The token can see several Cloudflare accounts (Home: 1a, Work: 2b). Ask the user to add the account ID after the token in Settings → Integrations → Cloudflare."),
    )

    @Test
    fun `any other message stays as it is`() = assertEquals("Vercel error 500: try later", saidToThePerson("Vercel error 500: try later"))
}
