package dev.locus.feature.onboarding

import dev.locus.core.designsystem.UiText
import dev.locus.core.ui.R as UiR
import kotlin.test.assertEquals
import dev.locus.core.agent.integrations.Integrations
import org.junit.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class IntegrationKeyTest {
    @Test
    fun `keys that can't work are caught before they show Connected`() {
        assertNull(keyProblem(Integrations.ntfy, "https://ntfy.sh/a-long-secret-name"))
        assertEquals(UiText.Res(UiR.string.ui_ntfy_problem), keyProblem(Integrations.ntfy, "a-long-secret-name"))
        assertEquals(UiText.Res(UiR.string.ui_ntfy_needs_https), keyProblem(Integrations.ntfy, "http://ntfy.example.com/alerts tk_abc"))
        assertNull(keyProblem(Integrations.ntfy, "http://192.168.1.20:8080/alerts tk_abc"))
        assertNull(keyProblem(Integrations.email, "smtps://me@example.com:pw@smtp.example.com:465 imaps://imap.example.com:993 Agent"))
        assertNotNull(keyProblem(Integrations.email, "my password"))
        // A plain key isn't checked, and an empty field isn't a problem yet.
        assertNull(keyProblem(Integrations.tavily, "anything"))
        assertNull(keyProblem(Integrations.ntfy, ""))
    }
}
