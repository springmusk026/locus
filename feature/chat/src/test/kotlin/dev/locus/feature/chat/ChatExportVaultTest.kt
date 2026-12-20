package dev.locus.feature.chat

import dev.locus.core.data.export.ShareCopies
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import org.junit.Test
import java.time.ZoneOffset
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the vault holds stays out of every export and shared reply, whatever its shape (#683). */
class ChatExportVaultTest {
    private val vaultValue = "quiet morning tea forty two"
    private val scrubber = ShareCopies.scrubberFor(listOf(vaultValue))
    private val text = "The phrase is $vaultValue, and DB_PASSWORD=s3cr3t-db-pass."

    @Test
    fun `an export with the vault's scrubber leaves out a vault value with no shape`() {
        val items = transcriptItems(listOf(Message("u1", "c", Role.USER, listOf(Part.Text(text)), 0)))
        val md = ChatExport.markdown("Vault", 1_793_448_000_000, items, ZoneOffset.UTC, scrubber = scrubber)
        assertFalse(vaultValue in md || "s3cr3t-db-pass" in md, md)
        assertTrue("The phrase is [redacted]" in md, md)
    }

    @Test
    fun `a shared reply and its picture leave it out too`() {
        assertFalse(vaultValue in ReplyShare.markdown(text, scrubber))
        assertFalse(vaultValue in ReplyShare.forImage(text, scrubber) { "" })
        assertTrue("token is [secret] here" == ReplyShare.markdown("token is [secret] here", scrubber))
    }
}
