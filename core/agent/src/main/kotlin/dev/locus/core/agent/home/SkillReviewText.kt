package dev.locus.core.agent.home

import dev.locus.core.agent.SkillScope

/*
 * The skill review's warnings and changes as data (docs/design/localization.md, "Text from the engine"):
 * Library words them in the app's language from the capability ids, hosts, packages and counts here, and
 * [SkillNote.english] / [SkillChange.english] are the English the review always said.
 */

/** A warning on the review sheet, worth reading before saving. */
sealed interface SkillNote {
    val english: String

    /** The skill has no manifest. */
    data object Undeclared : SkillNote {
        override val english get() = SkillReview.UNDECLARED
    }

    /** It may run Linux commands and lists hosts, which only fetches and the browser are held to. */
    data object LinuxUnlimited : SkillNote {
        override val english get() = "Linux commands aren't limited to the hosts listed: only fetches and the browser are."
    }

    /** [packages] (names, without their manager) have no exact version. */
    data class Unpinned(val packages: List<String>) : SkillNote {
        override val english get() = "Not pinned to an exact version: ${packages.joinToString()}. Each install may get a newer release."
    }

    /** The manifest's `allowed-tools` value, which Locus ignores. */
    data class AllowedTools(val tools: String) : SkillNote {
        override val english get() = "It lists allowed-tools ($tools). Locus doesn't pre-approve tools from a skill; your permissions still apply."
    }

    data object NoVersion : SkillNote {
        override val english get() = "It has no version number, so a changed copy can't be told apart from an update."
    }

    /** [count] hidden characters taken out of SKILL.md. */
    data class HiddenRemoved(val count: Int) : SkillNote {
        override val english get() =
            "Locus removed $count hidden ${characters(count)} from SKILL.md: text a person can't see but the model would have read."
    }

    /** [path] still holds [count] hidden characters: code isn't changed. */
    data class HiddenInFile(val path: String, val count: Int) : SkillNote {
        override val english get() =
            "$path has $count hidden ${characters(count)} (zero-width or direction-changing text). It's kept as it is: read the file closely, since such text can make code run differently from how it reads."
    }
}

private fun characters(n: Int) = if (n == 1) "character" else "characters"

/** One line of what changed against the skill of the same name ([SkillManifestDiff.changes]), new permissions first. */
sealed interface SkillChange {
    val english: String

    /** The old one declared a manifest and the new one doesn't. */
    data object NowUndeclared : SkillChange {
        override val english get() = "New: it no longer declares what it needs, so it would get your normal permissions"
    }

    /** A capability id ([SkillScope.GROUPS], a tool, or a scoped `mcp:`/`connector:`/`ssh:` one) that is new. */
    data class AddedCapability(val capability: String) : SkillChange {
        override val english get() = "New: ${lowerFirst(SkillScope.describe(capability))}"
    }

    data class AddedHost(val host: String) : SkillChange {
        override val english get() = "New: ${lowerFirst(SkillScope.describeHost(host))}"
    }

    /** A `manager:name` dependency. */
    data class AddedDependency(val dependency: String) : SkillChange {
        override val english get() = "New dependency: ${SkillReview.describeDependency(dependency)}"
    }

    data object NowDeclared : SkillChange {
        override val english get() = "Now declares what it needs, and is held to it"
    }

    data class RemovedCapability(val capability: String) : SkillChange {
        override val english get() = "Removed: ${lowerFirst(SkillScope.describe(capability))}"
    }

    data class RemovedHost(val host: String) : SkillChange {
        override val english get() = "Removed: ${lowerFirst(SkillScope.describeHost(host))}"
    }

    data class RemovedDependency(val dependency: String) : SkillChange {
        override val english get() = "Removed dependency: ${SkillReview.describeDependency(dependency)}"
    }
}

private fun lowerFirst(s: String) = s.replaceFirstChar { it.lowercaseChar() }
