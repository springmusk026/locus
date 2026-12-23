package dev.locus.feature.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.locus.core.agent.Rewind
import dev.locus.core.agent.prompt.MentionQuery
import dev.locus.core.agent.prompt.SlashQuery
import dev.locus.core.agent.tools.FileMentions
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The composer's built-in `/` commands and `@` list (docs/design/saved-prompts.md): what's offered when. */
class ComposerCommandsTest {

    @Test
    fun `a chat outside projects with nothing done offers only context and usage`() {
        assertEquals(listOf(SlashCommand.CONTEXT, SlashCommand.USAGE), SlashCommands.available(CommandContext()))
    }

    @Test
    fun `context is offered in every chat and acts at once`() {
        val contexts = listOf(CommandContext(), CommandContext(inProject = true), CommandContext(true, true, "m1", true), CommandContext(canSummarise = true))
        assertTrue(contexts.all { SlashCommand.CONTEXT in SlashCommands.available(it) })
        assertFalse(SlashCommand.CONTEXT.fillsBox)
        assertNull(SlashCommand.CONTEXT.prompt())
        assertEquals(listOf(SlashCommand.CONTEXT), SlashCommands.matching(SlashCommands.available(CommandContext()), "CON"))
    }

    @Test
    fun `usage is offered in every chat, by either name, and acts at once`() {
        val contexts = listOf(CommandContext(), CommandContext(inProject = true), CommandContext(true, true, "m1", true))
        assertTrue(contexts.all { SlashCommand.USAGE in SlashCommands.available(it) })
        assertFalse(SlashCommand.USAGE.fillsBox)
        listOf("us", "usage", "LIM", "limits").forEach { assertEquals(listOf(SlashCommand.USAGE), SlashCommands.matching(SlashCommands.available(CommandContext()), it)) }
        // A custom agent named "Usage" can't take the word.
        assertTrue(listOf("usage", "limits").all { it in AgentShortcuts.reserved(emptyList()) })
    }

    @Test
    fun `each command is offered only where it does something`() {
        assertEquals(listOf(SlashCommand.DIFF, SlashCommand.CONTEXT, SlashCommand.USAGE), SlashCommands.available(CommandContext(hasChanges = true)))
        assertEquals(listOf(SlashCommand.REWIND, SlashCommand.CONTEXT, SlashCommand.USAGE), SlashCommands.available(CommandContext(rewindTo = "m1")))
        assertEquals(listOf(SlashCommand.CONTEXT, SlashCommand.USAGE, SlashCommand.SUMMARISE), SlashCommands.available(CommandContext(canSummarise = true)))
        assertEquals(
            listOf(SlashCommand.CONTEXT, SlashCommand.USAGE, SlashCommand.REVIEW, SlashCommand.TEST, SlashCommand.INIT),
            SlashCommands.available(CommandContext(inProject = true)),
        )
        assertEquals(SlashCommand.entries.toList(), SlashCommands.available(CommandContext(true, true, "m1", true)))
    }

    @Test
    fun `what follows the slash picks commands by word or another name, ignoring case`() {
        val all = SlashCommand.entries.toList()
        assertEquals(all, SlashCommands.matching(all, ""))
        assertEquals(listOf(SlashCommand.DIFF), SlashCommands.matching(all, "Di"))
        assertEquals(listOf(SlashCommand.SUMMARISE), SlashCommands.matching(all, "summarize"))
        assertEquals(listOf(SlashCommand.SUMMARISE), SlashCommands.matching(all, "comp"))
        assertEquals(listOf(SlashCommand.TEST), SlashCommands.matching(all, "tests"))
        assertEquals(emptyList(), SlashCommands.matching(listOf(SlashCommand.DIFF), "review"))
        // Only the prompt commands fill the box; the others act.
        assertEquals(setOf(SlashCommand.REVIEW, SlashCommand.TEST, SlashCommand.INIT), all.filter { it.fillsBox }.toSet())
        assertTrue(all.filter { it.fillsBox }.all { it.prompt() != null })
        assertTrue(all.filterNot { it.fillsBox }.all { it.prompt() == null })
    }

    @Test
    fun `rewind goes to the last message the user sent, and only when Rewind here is offered on it`() {
        val items = listOf(
            ChatItem.User("u1", "first"),
            ChatItem.Assistant("a1", "ok"),
            ChatItem.User("u2", "second"),
            ChatItem.Assistant("a2", "done"),
        )
        assertEquals("u2", SlashCommands.rewindTarget(items, emptyMap(), running = false))
        assertNull(SlashCommands.rewindTarget(items, emptyMap(), running = true))
        assertNull(SlashCommands.rewindTarget(items, mapOf("u2" to MessageActions(rewind = Rewind.Unavailable.FIRST_MESSAGE)), running = false))
        assertNull(SlashCommands.rewindTarget(emptyList(), emptyMap(), running = false))
    }

    @Test
    fun `the at list opens at the cursor, never over a selection or a slash search`() {
        assertEquals(MentionQuery(4, 7, "sr"), composerMention(TextFieldValue("fix @sr", TextRange(7)), offered = true))
        assertNull(composerMention(TextFieldValue("fix @sr", TextRange(5, 7)), offered = true))
        assertNull(composerMention(TextFieldValue("fix @sr", TextRange(7)), offered = false))
        // `/` and `@` don't overlap: a slash search is one word from the start of the box.
        assertNull(MentionQuery.of("/re", 3))
        assertNull(SlashQuery.of("fix @sr"))
    }

    @Test
    fun `the at list says why it has no rows`() {
        assertEquals(MentionState.NoFiles, ComposerMentionsViewModel.stateFor(FileMentions.Listing(emptyList(), false), "a"))
        assertEquals(MentionState.NoMatch(capped = true), ComposerMentionsViewModel.stateFor(FileMentions.Listing(listOf("a.kt"), true), "zz"))
        assertEquals(MentionState.Found(listOf("src/a.kt")), ComposerMentionsViewModel.stateFor(FileMentions.Listing(listOf("src/a.kt", "b.md"), false), "a.k"))
        val many = (1..20).map { "f$it.txt" }
        assertEquals(ComposerMentionsViewModel.ROWS, (ComposerMentionsViewModel.stateFor(FileMentions.Listing(many, false), "") as MentionState.Found).paths.size)
    }
}
