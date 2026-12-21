package dev.locus.feature.chat.agents

import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.AgentPhoneStatus
import org.junit.Test
import kotlin.test.assertEquals

/** What an agent's sheet says about signing in (#733): a signed-in agent shows Signed in, whether or not a chat runs. */
class AgentSignInModeTest {
    private fun spec(id: String) = AgentCatalog.find(id, emptyList())!!

    private val opencode = spec("opencode")

    @Test
    fun `a signed-in agent with a chat running shows the signed-in section`() {
        assertEquals(SignInMode.SIGNED_IN, signInMode(AgentRow(opencode, AgentPhoneStatus.RUNNING, signedIn = true)))
        assertEquals(SignInMode.SIGNED_IN, signInMode(AgentRow(opencode, AgentPhoneStatus.READY)))
    }

    @Test
    fun `an agent that isn't signed in keeps the optional sign-in, running or not`() {
        for (status in listOf(AgentPhoneStatus.RUNNING, AgentPhoneStatus.READY_NO_SIGN_IN, AgentPhoneStatus.INSTALLED, AgentPhoneStatus.CHECKING_SIGN_IN)) {
            assertEquals(SignInMode.OPTIONAL, signInMode(AgentRow(opencode, status)), status.name)
        }
    }
}
