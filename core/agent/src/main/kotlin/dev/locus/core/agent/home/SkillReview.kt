package dev.locus.core.agent.home

import dev.locus.core.agent.SkillScope

/**
 * How a skill's manifest changed between the version the user has and the one being imported or
 * approved, like Chrome's permission diff on an extension update. [grown] means it may now do more:
 * the user must confirm before it replaces the old one.
 */
data class SkillManifestDiff(
    val addedCapabilities: List<String> = emptyList(),
    val removedCapabilities: List<String> = emptyList(),
    val addedHosts: List<String> = emptyList(),
    val removedHosts: List<String> = emptyList(),
    val addedDependencies: List<String> = emptyList(),
    val removedDependencies: List<String> = emptyList(),
    /** The old one declared a manifest and the new one doesn't: it would get the user's normal permissions. */
    val becameUndeclared: Boolean = false,
    /** The old one had no manifest and the new one has: it is now held to what it lists. */
    val becameDeclared: Boolean = false,
    val versionBefore: String? = null,
    val versionAfter: String? = null,
    /** Any file differs (by content hash). */
    val contentChanged: Boolean = false,
    /** It comes from somewhere else than the version the user has. */
    val sourceChanged: Boolean = false,
) {
    val grown: Boolean get() = becameUndeclared || addedCapabilities.isNotEmpty() || addedHosts.isNotEmpty() || addedDependencies.isNotEmpty()

    val shrunk: Boolean get() = becameDeclared || removedCapabilities.isNotEmpty() || removedHosts.isNotEmpty() || removedDependencies.isNotEmpty()

    /** The files changed but the version number didn't: either a silent update or a changed copy. */
    val changedWithoutVersionBump: Boolean get() = contentChanged && versionBefore == versionAfter

    /** Nothing at all changed. */
    val same: Boolean get() = !grown && !shrunk && !contentChanged && versionBefore == versionAfter

    /** The changes as data, new permissions first; Library words them. */
    fun changes(): List<SkillChange> = buildList {
        if (becameUndeclared) add(SkillChange.NowUndeclared)
        addedCapabilities.forEach { add(SkillChange.AddedCapability(it)) }
        addedHosts.forEach { add(SkillChange.AddedHost(it)) }
        addedDependencies.forEach { add(SkillChange.AddedDependency(it)) }
        if (becameDeclared) add(SkillChange.NowDeclared)
        removedCapabilities.forEach { add(SkillChange.RemovedCapability(it)) }
        removedHosts.forEach { add(SkillChange.RemovedHost(it)) }
        removedDependencies.forEach { add(SkillChange.RemovedDependency(it)) }
    }

    /** The [changes] that ask for more than before. */
    fun added(): List<SkillChange> = changes().filter {
        it is SkillChange.NowUndeclared || it is SkillChange.AddedCapability || it is SkillChange.AddedHost || it is SkillChange.AddedDependency
    }

    /** The changes in plain English words, new permissions first ([changes]). */
    fun lines(): List<String> = changes().map { it.english }

    companion object {
        /** Compares [old] (what the user has, with its pin) with [new]. */
        fun between(
            old: SkillManifest,
            oldHash: String?,
            oldSource: SkillSource?,
            new: SkillManifest,
            newHash: String?,
            newSource: SkillSource?,
        ): SkillManifestDiff {
            val bothDeclared = old.declared && new.declared
            fun added(a: List<String>, b: List<String>) = if (bothDeclared) (b - a.toSet()) else emptyList()
            return SkillManifestDiff(
                addedCapabilities = added(old.capabilities, new.capabilities),
                removedCapabilities = added(new.capabilities, old.capabilities),
                addedHosts = added(old.network, new.network),
                removedHosts = added(new.network, old.network),
                addedDependencies = added(old.dependencies.all(), new.dependencies.all()),
                removedDependencies = added(new.dependencies.all(), old.dependencies.all()),
                becameUndeclared = old.declared && !new.declared,
                becameDeclared = !old.declared && new.declared,
                versionBefore = old.version,
                versionAfter = new.version,
                contentChanged = oldHash != null && newHash != null && oldHash != newHash,
                sourceChanged = oldSource != null && newSource != null && !oldSource.sameOrigin(newSource),
            )
        }
    }
}

/**
 * What the import sheet shows for a skill: its manifest in plain words, where it came from, and, when
 * it would replace a skill of the same name, what changed.
 */
data class SkillReview(
    val name: String,
    val declared: Boolean,
    /** "Can run Linux commands. …", one per declared capability. */
    val capabilities: List<String>,
    /** "Can contact api.example.com", one per host. */
    val network: List<String>,
    /** "Alpine package poppler-utils", with "(not pinned)" where no exact version is given. */
    val dependencies: List<String>,
    /** Warnings worth reading before saving (unpinned packages, `allowed-tools` ignored, …). */
    val notes: List<String>,
    /** Where Locus got it ([SkillSource.describe]). */
    val source: String?,
    /** Where the author says it's published (the manifest's `source`). */
    val declaredSource: String?,
    val version: String?,
    /** The pin: [SkillManifest.contentHash] of what's being imported. */
    val hash: String,
    /** Whether the author pinned the files with `hash` (checked: an import that doesn't match never gets here). */
    val hashDeclared: Boolean,
    /** Set when it replaces a skill (active or draft) of the same name. */
    val diff: SkillManifestDiff?,
    /** The manifest's capability ids, which Library words; [capabilities] is their English. */
    val capabilityIds: List<String> = emptyList(),
    /** The manifest's `network` entries; [network] is their English. */
    val hosts: List<String> = emptyList(),
    /** `manager:name` dependencies, and which of them have no exact version; [dependencies] is their English. */
    val dependencyIds: List<String> = emptyList(),
    val unpinned: Set<String> = emptySet(),
    /** [notes] as data. */
    val noteData: List<SkillNote> = emptyList(),
) {
    companion object {
        const val UNDECLARED = "This skill doesn't declare what it needs; it gets your normal permissions."

        /** The review of [bundle]; [previous] is the skill it would replace, with that one's current content hash. */
        fun of(bundle: SkillBundle, previous: AgentHome.Skill? = null, previousHash: String? = null): SkillReview {
            val m = bundle.manifest
            val notes = buildList {
                if (!m.declared) add(SkillNote.Undeclared)
                if ("linux" in m.capabilities && m.network.isNotEmpty()) add(SkillNote.LinuxUnlimited)
                m.dependencies.unpinned().takeIf { it.isNotEmpty() }?.let { add(SkillNote.Unpinned(it.map { d -> d.substringAfter(':') })) }
                m.allowedTools?.let { add(SkillNote.AllowedTools(it)) }
                if (m.version == null) add(SkillNote.NoVersion)
                addAll(hiddenNoteData(bundle.hiddenRemoved, bundle.hiddenInFiles))
            }
            val diff = previous?.let {
                // The pin recorded at import wins: a skill saved under a new name has a rewritten SKILL.md.
                SkillManifestDiff.between(it.manifest, it.source?.contentHash ?: previousHash, it.source, m, bundle.contentHash, bundle.source)
            }
            return review(bundle.name, m, notes, bundle.source.describe(), bundle.contentHash, diff)
        }

        /** The same summary for a skill already saved (active or draft), for Library. [hash] is empty when it has no pin. */
        fun of(skill: AgentHome.Skill): SkillReview {
            val m = skill.manifest
            val notes = listOfNotNull(
                SkillNote.Undeclared.takeIf { !m.declared },
                SkillNote.LinuxUnlimited.takeIf { "linux" in m.capabilities && m.network.isNotEmpty() },
            )
            return review(skill.name, m, notes, skill.source?.describe(), skill.source?.contentHash.orEmpty(), diff = null)
        }

        private fun review(name: String, m: SkillManifest, notes: List<SkillNote>, source: String?, hash: String, diff: SkillManifestDiff?): SkillReview {
            val unpinned = m.dependencies.unpinned().toSet()
            return SkillReview(
                name = name,
                declared = m.declared,
                capabilities = m.capabilities.map(SkillScope::describe),
                network = m.network.map(SkillScope::describeHost),
                dependencies = m.dependencies.all().map { d -> describeDependency(d) + if (d in unpinned) " (not pinned)" else "" },
                notes = notes.map { it.english },
                source = source,
                declaredSource = m.source,
                version = m.version,
                hash = hash,
                hashDeclared = m.hash != null,
                diff = diff,
                capabilityIds = m.capabilities,
                hosts = m.network,
                dependencyIds = m.dependencies.all(),
                unpinned = unpinned,
                noteData = notes,
            )
        }

        /**
         * What the review says about hidden characters: how many were taken out of SKILL.md, and which other
         * files still hold some (code isn't changed: a bidi control there can make it run differently from
         * how it reads, so it's worth a close look).
         */
        fun hiddenNotes(removed: Int, inFiles: Map<String, Int>): List<String> = hiddenNoteData(removed, inFiles).map { it.english }

        /** [hiddenNotes] as data. */
        fun hiddenNoteData(removed: Int, inFiles: Map<String, Int>): List<SkillNote> = buildList {
            if (removed > 0) add(SkillNote.HiddenRemoved(removed))
            inFiles.entries.sortedBy { it.key }.forEach { (path, n) -> add(SkillNote.HiddenInFile(path, n)) }
        }

        /** "apk:jq" → "Alpine package jq", and so on. */
        fun describeDependency(d: String): String {
            val v = d.substringAfter(':')
            return when (d.substringBefore(':')) {
                "apk" -> "Alpine package $v"
                "npm" -> "npm package $v"
                "pip" -> "Python package $v"
                "skill" -> "the skill “$v”"
                else -> d
            }
        }
    }
}
