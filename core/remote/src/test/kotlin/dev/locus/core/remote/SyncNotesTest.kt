package dev.locus.core.data.remote

import org.junit.Test
import kotlin.test.assertEquals

/** The IMPORTANT paragraph (#808) for files resolved by the sync back, left by it, and from an earlier sync, mixed. */
class SyncNotesTest {
    private fun note(resolved: List<String>, unresolved: List<String>, earlier: List<String> = emptyList(), ranWith: List<String> = resolved + unresolved) =
        SyncNotes.important("build", SyncNotes.Files(resolved, unresolved, earlier), ranWith, "The command ran").trim().lines()

    @Test
    fun `one brought back and one left are each said as they are`() {
        assertEquals(
            listOf(
                "IMPORTANT: 2 files changed on both the phone and build since the last sync: a.txt, b.txt.",
                "The command ran with build's version of them, not the phone's.",
                "For a.txt, build's version is now in the project. The phone's version is safe in the workspace trash; nothing was lost.",
                "The phone's version of b.txt is still on the phone and wasn't copied to build.",
                "Tell the user, and compare the two versions before editing these files again.",
            ),
            note(listOf("a.txt"), listOf("b.txt")),
        )
    }

    @Test
    fun `only left, with one from an earlier sync`() {
        assertEquals(
            listOf(
                "IMPORTANT: 2 files changed on both the phone and build since the last sync: b.txt, old.txt.",
                "The command ran with build's version of b.txt, not the phone's.",
                "For old.txt, build's version is now in the project. The phone's version is safe in the workspace trash; nothing was lost.",
                "The phone's version of b.txt is still on the phone and wasn't copied to build.",
                "old.txt is from an earlier sync.",
                "Tell the user, and compare the two versions before editing these files again.",
            ),
            note(emptyList(), listOf("b.txt"), earlier = listOf("old.txt")),
        )
    }

    @Test
    fun `nothing to say is nothing`() {
        assertEquals("", SyncNotes.important("build", SyncNotes.Files(emptyList(), emptyList(), emptyList()), emptyList(), "x"))
    }
}
