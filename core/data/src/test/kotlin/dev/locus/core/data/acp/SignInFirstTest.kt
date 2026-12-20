package dev.locus.core.data.acp

import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The sign-in check before session/new ([signInFirst]). */
class SignInFirstTest {
    private val phone = ExternalWhere.Phone("projects/app")
    private val unauthenticated = AcpAuthStatus(AcpAuthStatus.State.UNAUTHENTICATED)

    @Test
    fun `no sign-in file stops an agent that needs one`() = runTest {
        assertEquals(ExternalPhase.SignIn.Why.NO_CREDENTIAL, signInFirst(phone, null, { false }) { unauthenticated })
    }

    @Test
    fun `an agent that needs no sign-in goes on without one`() = runTest {
        assertNull(signInFirst(phone, null, { false }, optional = true) { unauthenticated })
        // Its own "unauthenticated" is normal for it too.
        val ssh = ExternalWhere.Ssh("h1", "mac", "/Users/me/app")
        val advertises = AcpAgentInfo(1, "opencode", null, null, loadSession = false, promptImage = false, authMethods = emptyList(), authStatus = true)
        assertEquals(ExternalPhase.SignIn.Why.AGENT_SAID, signInFirst(ssh, advertises, { null }) { unauthenticated })
        assertNull(signInFirst(ssh, advertises, { null }, optional = true) { unauthenticated })
    }
}
