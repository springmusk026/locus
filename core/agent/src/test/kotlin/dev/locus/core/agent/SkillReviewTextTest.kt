package dev.locus.core.agent

import dev.locus.core.agent.home.SkillChange
import dev.locus.core.agent.home.SkillManifestDiff
import dev.locus.core.agent.home.SkillNote
import dev.locus.core.agent.home.SkillReview
import org.junit.Test
import kotlin.test.assertEquals

/** The skill review's notes and changes are data Library words; their English is what the review said before. */
class SkillReviewTextTest {

    @Test
    fun `each note's English is the review's English`() {
        assertEquals(SkillReview.UNDECLARED, SkillNote.Undeclared.english)
        assertEquals("Linux commands aren't limited to the hosts listed: only fetches and the browser are.", SkillNote.LinuxUnlimited.english)
        assertEquals("Not pinned to an exact version: jq, requests. Each install may get a newer release.", SkillNote.Unpinned(listOf("jq", "requests")).english)
        assertEquals(
            "It lists allowed-tools (Bash Read). Locus doesn't pre-approve tools from a skill; your permissions still apply.",
            SkillNote.AllowedTools("Bash Read").english,
        )
        assertEquals("It has no version number, so a changed copy can't be told apart from an update.", SkillNote.NoVersion.english)
        assertEquals(
            listOf(
                "Locus removed 1 hidden character from SKILL.md: text a person can't see but the model would have read.",
                "a.py has 3 hidden characters (zero-width or direction-changing text). It's kept as it is: read the file closely, since such text can make code run differently from how it reads.",
            ),
            SkillReview.hiddenNotes(1, mapOf("a.py" to 3)),
        )
        assertEquals(listOf(SkillNote.HiddenRemoved(2), SkillNote.HiddenInFile("a.py", 1)), SkillReview.hiddenNoteData(2, mapOf("a.py" to 1)))
    }

    @Test
    fun `a diff's changes are data, and its lines are their English`() {
        val diff = SkillManifestDiff(
            addedCapabilities = listOf("linux", "mcp:files"), addedHosts = listOf("*.example.com"), addedDependencies = listOf("apk:jq"),
            removedCapabilities = listOf("web"), removedHosts = listOf("api.old.example"), removedDependencies = listOf("pip:requests"),
            becameUndeclared = true,
        )
        assertEquals(
            listOf(
                SkillChange.NowUndeclared, SkillChange.AddedCapability("linux"), SkillChange.AddedCapability("mcp:files"),
                SkillChange.AddedHost("*.example.com"), SkillChange.AddedDependency("apk:jq"), SkillChange.RemovedCapability("web"),
                SkillChange.RemovedHost("api.old.example"), SkillChange.RemovedDependency("pip:requests"),
            ),
            diff.changes(),
        )
        assertEquals(
            listOf(
                "New: it no longer declares what it needs, so it would get your normal permissions",
                "New: can run Linux commands. Commands can reach any host; the network list can't limit them",
                "New: can use the MCP server “files”",
                "New: can contact example.com and its subdomains",
                "New dependency: Alpine package jq",
                "Removed: can search the web and look things up",
                "Removed: can contact api.old.example",
                "Removed dependency: Python package requests",
            ),
            diff.lines(),
        )
        assertEquals("Now declares what it needs, and is held to it", SkillManifestDiff(becameDeclared = true).lines().single())
    }
}
