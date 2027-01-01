package dev.locus.core.model

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest

/**
 * A MAC key Locus keeps where nothing else running as its uid can use it: in the app, an HMAC-SHA256
 * key in the Android Keystore (docs/design/linux-isolation.md, "Sealed permissions").
 */
interface IntegrityKey {
    /** HMAC-SHA256 of [data]. Throws if the key can't be used. */
    fun mac(data: ByteArray): ByteArray

    /**
     * True when the key didn't exist before this process created it. Nothing can have been sealed
     * with it yet, so state found without a seal is trusted once (an update from a version without
     * seals) and sealed. Loads or creates the key.
     */
    fun createdThisRun(): Boolean
}

/**
 * The key couldn't be used just now, and nothing says it's gone for good: the Keystore failed in a way that can
 * pass (busy, a system error). A check that meets it concludes nothing ([SealCheck.UNAVAILABLE]): sealed state is
 * neither trusted nor reset, and the key is kept. Only a key that is really invalidated or missing is replaced.
 */
class IntegrityKeyUnavailableException(cause: Throwable? = null) :
    IllegalStateException("The Android Keystore couldn't be used just now", cause)

/** Hex encoding and a constant-time comparison for seals. */
internal object Hex {
    fun of(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun equal(a: String, b: String): Boolean = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}

/** The outcome of checking sealed state. */
enum class SealCheck {
    /** Nothing is granted beyond the built-in defaults, so there is nothing to protect. */
    DEFAULTS,

    /** The seal matches. */
    VALID,

    /** No seal, and the key is new: state from a version without seals, trusted once and sealed. */
    FIRST_USE,

    /**
     * Sealed (or left unsealed as defaults) by a Locus that didn't yet seal the Telegram chat id and
     * `since`. Everything else checks out; those two are dropped ([PolicySeal.migrated]) and the
     * settings resealed, without an alert. For [EndpointSeal]: sealed before the SSH machines' alias
     * and login method were; the endpoints are resealed as they are, without an alert.
     */
    LEGACY,

    /** The seal is missing, wrong or can't be checked: the state was changed outside Locus. */
    TAMPERED,

    /**
     * The key couldn't be used just now ([IntegrityKeyUnavailableException]): nothing is known. The state is used
     * as restricted for the moment, but neither reset nor written back; the next check tries the key again.
     */
    UNAVAILABLE,
}

/**
 * The seal over the settings that grant permissions: the per-tool policies and the AI reviewer's
 * settings. Anything that changes them without the key (another process writing settings.json)
 * breaks the seal, and Locus then falls back to [restricted] and tells the user.
 */
object PolicySeal {
    private const val PREFIX = "v1:"
    private const val CONTEXT = "locus-tool-policies-v1"

    /** What is sealed, in a fixed order: tool names sorted, enums by name. */
    fun payload(s: AppSettings): ByteArray = payload(s, legacy = false)

    /**
     * [legacy]: the payload before the Telegram chat id and `since` were sealed, for [check]ing seals
     * made by that version. Settings that never set them give the same payload either way.
     */
    private fun payload(s: AppSettings, legacy: Boolean): ByteArray {
        val obj = JsonObject(
            linkedMapOf(
                "context" to JsonPrimitive(CONTEXT),
                "toolPolicies" to JsonObject(s.toolPolicies.toSortedMap().mapValues { JsonPrimitive(it.value.name) }),
                "reviewerMode" to JsonPrimitive(s.reviewerMode.name),
                "reviewerApprovesOutward" to JsonPrimitive(s.reviewerApprovesOutward),
            ).apply {
                // Only while Auto keeps one, so earlier seals still match.
                if (s.reviewerModeBeforeAuto != ReviewerMode.OFF) put("reviewerModeBeforeAuto", JsonPrimitive(s.reviewerModeBeforeAuto.name))
                // Only when there are any, so seals made before projects existed still match.
                val projects = s.projectPolicies.filterValues { !it.isEmpty }
                if (projects.isNotEmpty()) put("projectPolicies", JsonObject(projects.toSortedMap().mapValues { (_, p) -> projectPayload(p) }))
                // Likewise remote execution (docs/design/remote-execution.md): it sends a project's files off the phone.
                if (s.projectRemotes.isNotEmpty()) {
                    put(
                        "projectRemotes",
                        JsonObject(
                            s.projectRemotes.toSortedMap().mapValues { (_, r) ->
                                JsonObject(linkedMapOf("hostId" to JsonPrimitive(r.hostId), "folder" to JsonPrimitive(r.folder)))
                            },
                        ),
                    )
                }
                // Likewise the agents told a project's instructions (docs/design/external-agents.md, "What an agent is told").
                if (s.agentInstructions.isNotEmpty()) {
                    put("agentInstructions", JsonObject(s.agentInstructions.toSortedMap().mapValues { (_, ids) -> JsonArray(ids.sorted().map(::JsonPrimitive)) }))
                }
                // The automation intents (docs/design/android-bridge.md): which apps may start tasks.
                if (s.automationEnabled) put("automationEnabled", JsonPrimitive(true))
                if (s.automationCallers.isNotEmpty()) put("automationCallers", JsonObject(s.automationCallers.toSortedMap().mapValues { JsonPrimitive(it.value) }))
                if (s.automationSigners.isNotEmpty()) put("automationSigners", JsonObject(s.automationSigners.toSortedMap().mapValues { JsonPrimitive(it.value) }))
                // The Telegram remote channel (docs/design/telegram-remote.md): what the bot chat may do.
                // The chat id decides where remote messages go and which chat is read-only; since, which messages count.
                val t = s.telegramRemote
                if (if (legacy) !t.isLegacyDefault else !t.isDefault) {
                    put(
                        "telegramRemote",
                        JsonObject(
                            linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
                                "approvals" to JsonPrimitive(t.approvals),
                                "inbound" to JsonPrimitive(t.inbound),
                                "until" to JsonPrimitive(t.until),
                                "widened" to JsonPrimitive(t.widened),
                            ).apply {
                                if (!legacy) {
                                    put("since", JsonPrimitive(t.since))
                                    put("chatId", t.chatId?.let(::JsonPrimitive) ?: JsonNull)
                                }
                            },
                        ),
                    )
                }
                // Remembered approvals (docs/design/remembered-approvals.md): each one allows calls without asking.
                if (s.rememberedApprovals.isNotEmpty()) put("rememberedApprovals", JsonArray(s.rememberedApprovals.sortedBy { it.id }.map(::rulePayload)))
                // MCP tool pins (docs/design/mcp-connectors.md, "Tool pinning"): each one lets a tool definition reach the model.
                if (!s.mcpToolPins.isEmpty) put("mcpToolPins", pinsPayload(s.mcpToolPins))
                // Connected folders (docs/design/connected-folders.md): which the agent may change, and which project chats see them.
                if (s.connectedFolders.isNotEmpty()) put("connectedFolders", JsonArray(s.connectedFolders.sortedBy { it.id }.map(::folderPayload)))
                // "Ask before saving to memory" (docs/design/memory-approval.md): only when it isn't the default, so older seals still match.
                if (s.memoryApproval != MemoryApproval.OUTSIDE_CONTENT) put("memoryApproval", JsonPrimitive(s.memoryApproval.name))
                // Project rules (docs/design/rules.md): commands Locus runs and blocks for the user. Only when there are any.
                val rules = s.projectRules.filterValues { it.isNotEmpty() }
                if (rules.isNotEmpty()) put("projectRules", JsonObject(rules.toSortedMap().mapValues { (_, list) -> JsonArray(list.map(::projectRulePayload)) }))
                // Custom external agents (docs/design/external-agents.md): commands Locus runs. Only when there are any.
                if (s.customAgents.isNotEmpty()) put("customAgents", JsonArray(s.customAgents.sortedBy { it.id }.map(::customAgentPayload)))
            },
        )
        return obj.toString().encodeToByteArray()
    }

    /** Everything about a rule, in list order (the order rules run in). */
    private fun projectRulePayload(r: ProjectRule) = JsonObject(
        linkedMapOf(
            "id" to JsonPrimitive(r.id),
            "name" to JsonPrimitive(r.name),
            "trigger" to JsonPrimitive(r.trigger.name),
            "pattern" to JsonPrimitive(r.pattern),
            "command" to JsonPrimitive(r.command),
            "timeoutSeconds" to JsonPrimitive(r.timeoutSeconds),
            "message" to JsonPrimitive(r.message),
            "enabled" to JsonPrimitive(r.enabled),
            "suspended" to JsonPrimitive(r.suspended),
            "createdAt" to JsonPrimitive(r.createdAt),
            // Only when set, so seals made before restored rules were marked still match.
        ) + if (r.restored) mapOf("restored" to JsonPrimitive(true)) else emptyMap(),
    )

    private fun rulePayload(r: RememberedApproval) = JsonObject(
        linkedMapOf(
            "id" to JsonPrimitive(r.id),
            "tool" to JsonPrimitive(r.tool),
            "kind" to JsonPrimitive(r.kind.name),
            "value" to JsonPrimitive(r.value),
            "projectId" to (r.projectId?.let(::JsonPrimitive) ?: JsonNull),
            "conversationId" to (r.conversationId?.let(::JsonPrimitive) ?: JsonNull),
            "createdAt" to JsonPrimitive(r.createdAt),
            "expiresAt" to (r.expiresAt?.let(::JsonPrimitive) ?: JsonNull),
        ),
    )

    private fun customAgentPayload(c: CustomAgent) =
        JsonObject(linkedMapOf("id" to JsonPrimitive(c.id), "name" to JsonPrimitive(c.name), "command" to JsonPrimitive(c.command)))

    private fun folderPayload(f: ConnectedFolder) = JsonObject(
        linkedMapOf(
            "id" to JsonPrimitive(f.id),
            "name" to JsonPrimitive(f.name),
            "treeUri" to JsonPrimitive(f.treeUri),
            "readOnly" to JsonPrimitive(f.readOnly),
            "hiddenWritable" to JsonPrimitive(f.hiddenWritable),
            "projectIds" to JsonArray(f.projectIds.sorted().map(::JsonPrimitive)),
        ),
    )

    /** What makes a pin trusted: its hash and when it was approved. The kept text is only shown in the diff. */
    private fun pinsPayload(p: McpToolPins) = JsonObject(
        linkedMapOf(
            "noFirstUse" to JsonPrimitive(p.noFirstUse),
            "servers" to JsonObject(
                p.servers.toSortedMap().mapValues { (_, tools) ->
                    JsonObject(
                        tools.toSortedMap().mapValues { (_, pin) ->
                            JsonObject(linkedMapOf("hash" to JsonPrimitive(pin.hash), "approvedAt" to JsonPrimitive(pin.approvedAt)))
                        },
                    )
                },
            ),
            // Only when there are any, so seals made before restored connectors were marked still match.
        ) + (if (p.restored.isEmpty()) emptyMap() else mapOf("restored" to JsonArray(p.restored.sorted().map(::JsonPrimitive)))) +
            if (p.skills.isEmpty()) emptyMap() else mapOf("skills" to skillsPayload(p.skills)),
    )

    /** What lets a server's skill reach the model: what was approved, where, its name, and the description prompts give. The files' list is only shown. */
    private fun skillsPayload(skills: Map<String, Map<String, McpSkillPin>>) = JsonObject(
        skills.toSortedMap().mapValues { (_, list) ->
            JsonObject(list.toSortedMap().mapValues { (_, pin) -> JsonArray(listOf(pin.hash, pin.server, pin.label, pin.description).map(::JsonPrimitive)) })
        },
    )

    private fun projectPayload(p: ProjectPolicy) = JsonObject(
        linkedMapOf(
            "toolPolicies" to JsonObject(p.toolPolicies.toSortedMap().mapValues { JsonPrimitive(it.value.name) }),
            "widened" to JsonArray(p.widened.sorted().map(::JsonPrimitive)),
            "allowedConnectors" to (p.allowedConnectors?.let { set -> JsonArray(set.sorted().map(::JsonPrimitive)) } ?: JsonNull),
        ),
    )

    /**
     * True when nothing is granted beyond the defaults: no overrides, reviewer off, no project
     * permissions (even narrowing ones are sealed, so a change to them is noticed).
     */
    fun isDefault(s: AppSettings): Boolean =
        s.toolPolicies.isEmpty() && s.reviewerMode == ReviewerMode.OFF && s.reviewerModeBeforeAuto == ReviewerMode.OFF && !s.reviewerApprovesOutward && projectsDefault(s) &&
            !s.automationEnabled && s.automationCallers.isEmpty() && s.telegramRemote.isDefault &&
            s.rememberedApprovals.isEmpty() && s.mcpToolPins.isEmpty && s.connectedFolders.isEmpty() && s.memoryApproval == MemoryApproval.OUTSIDE_CONTENT &&
            s.customAgents.isEmpty()

    /** [isDefault] for what is set per project. */
    private fun projectsDefault(s: AppSettings): Boolean =
        s.projectPolicies.values.all { it.isEmpty } && s.projectRemotes.isEmpty() && s.projectRules.values.all { it.isEmpty() } && s.agentInstructions.isEmpty()

    fun seal(s: AppSettings, key: IntegrityKey): String = PREFIX + Hex.of(key.mac(payload(s)))

    /** The seal the version before the chat id and `since` were sealed would have made. */
    internal fun legacySeal(s: AppSettings, key: IntegrityKey): String = PREFIX + Hex.of(key.mac(payload(s, legacy = true)))

    fun sealed(s: AppSettings, key: IntegrityKey): AppSettings = s.copy(policySeal = seal(s, key))

    /** Whether the Telegram fields only this version seals are set. */
    private fun hasNewlySealed(s: AppSettings) = s.telegramRemote.chatId != null || s.telegramRemote.since != 0L

    fun check(s: AppSettings, key: IntegrityKey): SealCheck = try {
        when {
            isDefault(s) -> SealCheck.DEFAULTS
            s.policySeal.isNotEmpty() && Hex.equal(s.policySeal, seal(s, key)) -> SealCheck.VALID
            // An install from before the chat id was sealed: its seal (or, with nothing else granted,
            // its lack of one) covers everything but the chat id and since, which [migrated] drops.
            hasNewlySealed(s) && s.policySeal.isNotEmpty() && Hex.equal(s.policySeal, legacySeal(s, key)) -> SealCheck.LEGACY
            hasNewlySealed(s) && s.policySeal.isEmpty() && isDefault(s.copy(telegramRemote = TelegramRemoteSettings())) &&
                s.telegramRemote.isLegacyDefault -> SealCheck.LEGACY
            s.policySeal.isEmpty() && key.createdThisRun() -> SealCheck.FIRST_USE
            else -> SealCheck.TAMPERED
        }
    } catch (_: IntegrityKeyUnavailableException) {
        SealCheck.UNAVAILABLE
    } catch (_: Exception) {
        SealCheck.TAMPERED
    }

    /**
     * Settings that checked out as [SealCheck.LEGACY], with the fields their seal didn't cover made safe:
     * the chat id is dropped (the next remote message makes a new Telegram chat), and while remote mode
     * is on, messages from before [now] are ignored. Replaying an old seal therefore can't point remote
     * messages at another chat or let older messages in.
     */
    fun migrated(s: AppSettings, now: Long): AppSettings {
        val t = s.telegramRemote
        return s.copy(telegramRemote = t.copy(chatId = null, since = if (t.inbound) maxOf(t.since, now) else 0L))
    }

    /**
     * What is kept of state that failed its check: only what restricts. Allow overrides are dropped
     * (those tools go back to their defaults: only reads run without asking), Ask and Deny overrides
     * stay (in projects too, where widenings are dropped), and the reviewer is off, so every action that would ask comes to the user.
     */
    fun restricted(s: AppSettings): AppSettings = s.copy(
        toolPolicies = s.toolPolicies.filterValues { it != ToolPolicy.ALLOW },
        reviewerMode = ReviewerMode.OFF,
        reviewerModeBeforeAuto = ReviewerMode.OFF,
        reviewerApprovesOutward = false,
        projectPolicies = s.projectPolicies.mapValues { it.value.restricted() },
        // Back to Linux on the phone: nothing leaves it until the user links a machine again.
        projectRemotes = emptyMap(),
        agentInstructions = emptyMap(),
        // Other apps can't start tasks again until the user turns it back on; "never" answers stay.
        automationEnabled = false,
        automationCallers = s.automationCallers.filterValues { !it },
        automationSigners = emptyMap(),
        // The Telegram chat can't approve or start anything until the user turns it on again, and its
        // chat id isn't trusted either: the next remote message makes a new Telegram chat.
        telegramRemote = s.telegramRemote.copy(approvals = false, inbound = false, widened = false, chatId = null, since = 0L),
        // Every remembered approval allows something, so none survives a broken seal.
        rememberedApprovals = emptyList(),
        // A custom agent is a command Locus runs: none survives a broken seal (docs/design/external-agents.md).
        customAgents = emptyList(),
        // Approved MCP tool definitions can't be told from planted ones: every tool waits for review again.
        mcpToolPins = if (s.mcpToolPins.isEmpty) s.mcpToolPins else s.mcpToolPins.forReview(),
        // Connected folders stay connected (the grant is Android's), but the agent may only read them, and
        // only chats outside projects see them, until the user switches that back on.
        connectedFolders = s.connectedFolders.map { it.copy(readOnly = true, hiddenWritable = false, projectIds = emptyList()) },
        // A rule changed outside Locus could run a planted command or tell the agent anything: every rule is
        // suspended until the user looks at it and resumes it (docs/design/rules.md, "Sealing").
        projectRules = s.projectRules.mapValues { (_, list) -> list.map { it.copy(suspended = true, restored = false) } },
        policySeal = "",
    )
}

/**
 * The seal over where requests and keys go: each provider's address, format and network settings
 * (header names, proxy, trusted certificates), the default proxy and imported certificates, and each
 * SSH machine's address, user, confirmed host key, alias and login method. Changing any of them outside Locus could send an
 * API key and the conversation to another server, or a project to another machine, without a word.
 *
 * It has a Keystore key of its own ([AppSettings.endpointSeal]): the key's existence marks that this
 * install has sealed its endpoints, so an empty seal is trusted only in the run that creates that key
 * (the update from a version without it), never because a file was rolled back. On a broken seal,
 * [restricted] keeps the settings but sends no key until the user confirms each address, drops proxies
 * and certificates, and clears SSH host keys so the next connection asks again.
 */
object EndpointSeal {
    private const val PREFIX = "e2:"

    /** Seals made before each SSH machine's alias and login method were sealed (#709): [check] takes one as [SealCheck.LEGACY]. */
    private const val LEGACY_PREFIX = "e1:"
    private const val CONTEXT = "locus-endpoints-v1"

    /**
     * What the seal covers. [legacy]: the payload before the SSH machines' alias and login method were sealed, for
     * [check]ing seals made by that version. Without SSH machines both payloads are the same.
     */
    fun payload(s: AppSettings, legacy: Boolean = false): ByteArray = JsonObject(
        linkedMapOf(
            "context" to JsonPrimitive(CONTEXT),
            "providers" to JsonArray(s.providers.sortedBy { it.id }.map(::providerPayload)),
            "proxy" to proxyPayload(s.network.proxy),
            "certificates" to JsonArray(
                s.network.certificates.sortedBy { it.id }.map { c ->
                    JsonObject(
                        linkedMapOf(
                            "id" to JsonPrimitive(c.id),
                            // The PEM itself, not the stored fingerprint, which is only a label.
                            "pem" to JsonPrimitive(ConnectorSealFormat.sha256(c.pem.encodeToByteArray())),
                            "allProviders" to JsonPrimitive(c.allProviders),
                        ),
                    )
                },
            ),
            "sshHosts" to JsonArray(s.sshHosts.sortedBy { it.id }.map { sshHostPayload(it, legacy) }),
        ).apply {
            // Only when there are any, so seals made before drafts existed still match (docs/design/provider-drafts.md).
            if (s.providerDrafts.isNotEmpty()) put("providerDrafts", JsonArray(s.providerDrafts.sortedBy { it.id }.map(::draftPayload)))
        },
    ).toString().encodeToByteArray()

    /**
     * A machine's address, user and confirmed host key, and (since #709) the alias the tools and approval cards name
     * it by and how Locus logs in: an alias swapped outside Locus ("sandbox" for "prod") breaks the seal.
     */
    private fun sshHostPayload(h: SshHost, legacy: Boolean) = JsonObject(
        linkedMapOf<String, JsonElement>(
            "id" to JsonPrimitive(h.id),
            "host" to JsonPrimitive(h.host),
            "port" to JsonPrimitive(h.port),
            "user" to JsonPrimitive(h.user),
            "fingerprint" to JsonPrimitive(h.fingerprint),
        ).apply {
            if (!legacy) {
                put("alias", JsonPrimitive(h.alias))
                put("auth", JsonPrimitive(h.auth))
            }
        },
    )

    /** Everything about a draft: where it would send requests, and what the review warns about. */
    private fun draftPayload(d: ProviderDraft) = JsonObject(
        linkedMapOf(
            "id" to JsonPrimitive(d.id),
            "name" to JsonPrimitive(d.name),
            "api" to JsonPrimitive(d.api.name),
            "baseUrl" to JsonPrimitive(d.baseUrl),
            "models" to JsonArray(d.models.map(::JsonPrimitive)),
            "headers" to JsonObject(d.headers.toSortedMap().mapValues { JsonPrimitive(it.value) }),
            "conversationId" to (d.conversationId?.let(::JsonPrimitive) ?: JsonNull),
            "chatTitle" to (d.chatTitle?.let(::JsonPrimitive) ?: JsonNull),
            "taintSources" to JsonArray(d.taintSources.map(::JsonPrimitive)),
            "userNamedHost" to JsonPrimitive(d.userNamedHost),
            "createdAt" to JsonPrimitive(d.createdAt),
        ).apply {
            if (d.fields.isNotEmpty()) put("fields", JsonObject(d.fields.toSortedMap().mapValues { JsonPrimitive(it.value) }))
        },
    )

    private fun providerPayload(p: ProviderConfig) = JsonObject(
        linkedMapOf(
            "id" to JsonPrimitive(p.id),
            "format" to JsonPrimitive(p.format.name),
            "baseUrl" to JsonPrimitive(p.baseUrl),
            "addressUnconfirmed" to JsonPrimitive(p.addressUnconfirmed),
            "headerNames" to JsonArray(p.network.headerNames.sorted().map(::JsonPrimitive)),
            "allowAuthOverride" to JsonPrimitive(p.network.allowAuthOverride),
            "proxyMode" to JsonPrimitive(p.network.proxyMode.name),
            "proxy" to proxyPayload(p.network.proxy),
            "certificateIds" to JsonArray(p.network.certificateIds.sorted().map(::JsonPrimitive)),
        ).apply {
            // Only when there are any, so seals made before added request fields (#898) still match.
            if (p.network.fieldNames.isNotEmpty()) put("fieldNames", JsonArray(p.network.fieldNames.sorted().map(::JsonPrimitive)))
            // Only when on, so seals made before the HTTP/1.1 switch (#778) still match.
            if (p.network.http1Only) put("http1Only", JsonPrimitive(true))
        },
    )

    private fun proxyPayload(p: ProxyConfig?) = p?.let {
        JsonObject(
            linkedMapOf(
                "type" to JsonPrimitive(it.type.name),
                "host" to JsonPrimitive(it.host),
                "port" to JsonPrimitive(it.port),
                "hasCredentials" to JsonPrimitive(it.hasCredentials),
            ),
        )
    } ?: JsonNull

    /** Nothing to protect: no providers, SSH machines, proxy or certificates. */
    fun isDefault(s: AppSettings): Boolean = s.providers.isEmpty() && s.providerDrafts.isEmpty() && s.sshHosts.isEmpty() && s.network == NetworkDefaults()

    fun seal(s: AppSettings, key: IntegrityKey): String = PREFIX + Hex.of(key.mac(payload(s)))

    /** The seal the version before the SSH machines' alias and login method were sealed would have made (the store's tests write one). */
    fun legacySeal(s: AppSettings, key: IntegrityKey): String = LEGACY_PREFIX + Hex.of(key.mac(payload(s, legacy = true)))

    fun sealed(s: AppSettings, key: IntegrityKey): AppSettings = s.copy(endpointSeal = if (isDefault(s)) "" else seal(s, key))

    /**
     * [firstUseAllowed]: no endpoint seal has been written in this process yet. An empty seal is
     * trusted only then, and only when the key is new (an update from a version that didn't seal endpoints).
     */
    fun check(s: AppSettings, key: IntegrityKey, firstUseAllowed: Boolean = true): SealCheck = try {
        when {
            isDefault(s) -> SealCheck.DEFAULTS
            s.endpointSeal.isNotEmpty() && Hex.equal(s.endpointSeal, seal(s, key)) -> SealCheck.VALID
            // Sealed by an update from before the alias and login method were: everything else checks out, and the
            // store seals it again in the new format, so a machine's host key isn't asked for again.
            s.endpointSeal.startsWith(LEGACY_PREFIX) && Hex.equal(s.endpointSeal, legacySeal(s, key)) -> SealCheck.LEGACY
            s.endpointSeal.isEmpty() && firstUseAllowed && key.createdThisRun() -> SealCheck.FIRST_USE
            else -> SealCheck.TAMPERED
        }
    } catch (_: IntegrityKeyUnavailableException) {
        SealCheck.UNAVAILABLE
    } catch (_: Exception) {
        SealCheck.TAMPERED
    }

    /**
     * Settings whose endpoints failed their check, made safe without losing them: every provider with
     * an address waits for the user to confirm it before its key is sent, proxies and imported
     * certificates are dropped (they could intercept traffic) and so is replacing the credential header,
     * and SSH host keys are cleared, so each machine's key is confirmed again on the next connection.
     */
    fun restricted(s: AppSettings): AppSettings = s.copy(
        providers = s.providers.map { p ->
            p.copy(
                addressUnconfirmed = p.addressUnconfirmed || p.baseUrl.isNotBlank(),
                network = p.network.withoutOwnRoute().copy(allowAuthOverride = false),
            )
        },
        network = NetworkDefaults(),
        sshHosts = s.sshHosts.map { it.copy(fingerprint = "") },
        // A draft changed or planted outside Locus could carry a forged origin or a cleared taint flag: dropped.
        providerDrafts = emptyList(),
        endpointSeal = "",
    )
}

/**
 * The seal over which connectors the user approved: each active connector's id and the SHA-256 of
 * its file. A connector file added or changed outside Locus doesn't match, and is sent back to
 * drafts for review.
 */
object ConnectorSealFormat {
    private const val CONTEXT = "locus-connectors-v1"

    fun sha256(bytes: ByteArray): String = Hex.of(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun payload(connectors: Map<String, String>): ByteArray = JsonObject(
        linkedMapOf(
            "context" to JsonPrimitive(CONTEXT),
            "connectors" to JsonObject(connectors.toSortedMap().mapValues { JsonPrimitive(it.value) }),
        ),
    ).toString().encodeToByteArray()

    fun mac(connectors: Map<String, String>, key: IntegrityKey): String = Hex.of(key.mac(payload(connectors)))

    /** Throws [IntegrityKeyUnavailableException] when the key can't be used just now: that's no answer either way. */
    fun matches(connectors: Map<String, String>, mac: String, key: IntegrityKey): Boolean = try {
        Hex.equal(mac, mac(connectors, key))
    } catch (e: IntegrityKeyUnavailableException) {
        throw e
    } catch (_: Exception) {
        false
    }
}

/**
 * The seal over what instructs the agent and that the user approved: active skills, helper
 * definitions and the persona files (docs/design/linux-isolation.md, "Sealed instructions"). Each
 * set has its own [context], so a manifest sealed for one set can't be replayed as another's.
 */
object InstructionSealFormat {
    fun payload(context: String, items: Map<String, String>): ByteArray = JsonObject(
        linkedMapOf(
            "context" to JsonPrimitive(context),
            "items" to JsonObject(items.toSortedMap().mapValues { JsonPrimitive(it.value) }),
        ),
    ).toString().encodeToByteArray()

    fun mac(context: String, items: Map<String, String>, key: IntegrityKey): String = Hex.of(key.mac(payload(context, items)))

    /** Throws [IntegrityKeyUnavailableException] when the key can't be used just now: that's no answer either way. */
    fun matches(context: String, items: Map<String, String>, mac: String, key: IntegrityKey): Boolean = try {
        Hex.equal(mac, mac(context, items, key))
    } catch (e: IntegrityKeyUnavailableException) {
        throw e
    } catch (_: Exception) {
        false
    }
}
