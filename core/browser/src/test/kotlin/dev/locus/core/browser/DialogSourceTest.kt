package dev.locus.core.browser

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DialogSourceTest {
    @Test
    fun thePageItselfIsNamedByItsOwnHost() {
        assertEquals("bank.example" to false, DialogSource.of("https://bank.example/login?next=1", "https://bank.example/login"))
    }

    @Test
    fun aThirdPartyFrameIsAnEmbeddedPageNotTheBank() {
        // The ad on the sign-in page asks for the password: the sheet must not say "bank.example says".
        assertEquals("ads.example" to true, DialogSource.of("https://ads.example/frame", "https://bank.example/login"))
    }

    @Test
    fun blankAndSrcdocFramesAreNeverNamedAsThePage() {
        // An ad frame can make an about:blank child and call confirm() from it: its creator can't be told.
        assertEquals("" to true, DialogSource.of("about:blank", "https://bank.example/"))
        assertEquals("" to true, DialogSource.of("about:srcdoc", "https://bank.example/"))
        assertEquals("bank.example" to false, DialogSource.of(null, "https://bank.example/"))
        // A tab whose own page is blank: that's the page itself.
        assertEquals("" to false, DialogSource.of("about:blank", "about:blank"))
    }

    @Test
    fun blobFramesKeepTheirCreatorsOriginAndOpaqueFramesAreUnknown() {
        assertEquals("bank.example" to false, DialogSource.of("blob:https://bank.example/0b7c", "https://bank.example/"))
        assertEquals("" to true, DialogSource.of("data:text/html,<script>prompt(1)</script>", "https://bank.example/"))
    }

    @Test
    fun theModelHearsTheTabAndTheFrame() {
        val note = DialogSource.describe(PendingDialog("prompt", "Session expired", "", from = "ads.example", embedded = true, tab = 2))
        assertTrue("tab 2" in note)
        assertTrue("embedded page at ads.example" in note)
        assertEquals("tab 1, bank.example", DialogSource.describe(PendingDialog("confirm", "Leave?", "", from = "bank.example", tab = 1)))
    }
}
