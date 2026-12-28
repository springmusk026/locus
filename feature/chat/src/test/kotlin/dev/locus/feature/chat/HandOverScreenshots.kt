package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.locus.core.browser.CodeEnd
import dev.locus.core.browser.CodeOffer
import dev.locus.core.browser.CodeStep
import dev.locus.core.browser.HandOver
import dev.locus.core.data.agent.RunState
import dev.locus.core.data.needsyou.NeedsYouFeed
import dev.locus.core.data.needsyou.Waiting
import dev.locus.core.designsystem.Spacing
import dev.locus.core.screenshot.ScreenshotTest
import org.junit.Test
import org.robolectric.annotation.Config

/** "Your turn" with a field for a sign-in code (docs/design/browser.md): in the chat, and every state of the card. */
class HandOverScreenshots : ScreenshotTest() {
    private val short = "https://accounts.example.com"
    private val long = "https://login.eu-west-3.secure-identity-gateway.customer-accounts.northern-mutual-savings-bank.example.co.uk:8443"
    private fun offer(origin: String) = CodeStep.Offered(CodeOffer(origin, "e1", "doc", maxLength = -1))

    @Test
    fun inChat() = snap("chat-hand-over-code") {
        ChatScreen(
            state = Fx.state(Fx.conversation.take(1), title = "Pay the electricity bill", run = RunState(running = true, activeTool = "browser_ask_user", step = 3))
                .copy(browserHandoff = MESSAGE, browserCode = offer(short), browserHasPage = true, browserTitle = "Sign in", browserUrl = "$short/login"),
            onBack = {}, onOpenBrowser = {}, onSend = {}, onStop = {}, onAnswer = { _, _ -> }, onDismissMessages = {}, onResume = {},
        )
    }

    @Test
    fun states() = snap("hand-over-states", heightDp = 2600) { States(MESSAGE) }

    @Test
    @Config(qualifiers = "+ar")
    fun statesArabic() = snap("hand-over-states-ar", heightDp = 2600) { States("يحتاج الموقع إلى الرمز المرسل إلى هاتفك.") }

    @Test
    @Config(qualifiers = "+es")
    fun statesSpanish() = snap("hand-over-states-es", heightDp = 2600) { States("El sitio pide el código que envió a tu teléfono.") }

    /** Home's Needs you: the card with the field, and a locked chat's row. */
    @Test
    fun needsYou() = snap("hand-over-needs-you", heightDp = 900) {
        Surface {
            LazyColumn(Modifier.padding(Spacing.lg)) {
                val waiting = listOf(
                    Waiting.Browser("c1", HandOver(MESSAGE, offer(short)), "Pay the electricity bill", 2),
                    Waiting.Browser("c2", null, "", 1),
                )
                needsYouSection(NeedsYouFeed(waiting = waiting), NeedsYouActions(), now = 0)
            }
        }
    }

    @Composable
    private fun States(message: String) = Surface {
        Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            HandOverCard(HandOver(message, offer(long)), {})
            HandOverCard(HandOver(message, offer(short)), {}, inNeedsYou = true, byline = "Pay the electricity bill")
            HandOverCard(HandOver(message, CodeStep.Filling(short)), {})
            CodeEnd.entries.forEach { HandOverCard(HandOver(message, CodeStep.Ended(it)), {}) }
        }
    }

    private companion object {
        const val MESSAGE = "The site wants the code it sent to your phone. Type it on the page, then tap Done."
    }
}
