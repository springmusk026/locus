package dev.locus.core.data.acp

import dev.locus.core.model.CustomAgent

/** One step of installing an agent in Locus's Linux, shown as a row of the install sheet. */
data class InstallStep(val kind: Kind, val command: String) {
    enum class Kind {
        /** `apk add …`: Alpine packages the agent needs. */
        PACKAGES,

        /** `npm install -g …`. */
        NPM,

        /** A release archive from the ACP registry, checked against its SHA-256, unpacked and linked. */
        DOWNLOAD,
    }
}

/**
 * An agent Locus knows how to start. [command] is the ACP launch as one shell line; [binary] is what
 * `command -v` looks for to tell whether it's installed. [phoneInstall] null: it can't run in Locus's
 * Linux (no build for Alpine's musl), only on a desktop over SSH.
 */
data class ExternalAgentSpec(
    val id: String,
    val name: String,
    val command: String,
    val binary: String,
    val phoneInstall: List<InstallStep>?,
    /** What to run in the terminal to sign in, on the phone; null: the agent asks inside the chat. */
    val signIn: String?,
    /** What to run on a desktop to install it, shown when it's missing there. */
    val desktopInstall: String,
    /** What to run on a desktop to sign in. */
    val desktopSignIn: String?,
    /** Bun-built: may stop with "Bad system call" under proot on some phones. */
    val prootRisk: Boolean = false,
    /** The source the commands were checked against. */
    val source: String,
    /** A custom agent the user added. */
    val custom: Boolean = false,
) {
    val runsOnPhone: Boolean get() = phoneInstall != null

    /** The install steps as one script: stops at the first failure, says which step it ran. */
    fun installScript(): String? = phoneInstall?.let { steps ->
        buildString {
            appendLine("set -e")
            steps.forEachIndexed { i, step ->
                appendLine("echo '${STEP_MARK}${i + 1}'")
                appendLine(step.command)
            }
            appendLine("command -v $binary >/dev/null")
            appendLine("echo '$DONE_MARK'")
        }
    }

    companion object {
        /** A line the install script prints before step n (1-based), so the sheet can tick steps off. */
        const val STEP_MARK = "@@locus-step "
        const val DONE_MARK = "@@locus-done"

        fun custom(agent: CustomAgent) = ExternalAgentSpec(
            id = agent.id,
            name = agent.name,
            command = agent.command,
            binary = agent.command.trim().substringBefore(' '),
            phoneInstall = emptyList(),
            signIn = null,
            desktopInstall = "",
            desktopSignIn = null,
            source = "",
            custom = true,
        )
    }
}

/**
 * The agents Locus offers by name (docs/design/external-agents.md, "Agents"). Commands were checked on
 * 2026-12-07 against each vendor's own documentation and the official ACP registry
 * (github.com/agentclientprotocol/registry, commit 1383681, its `agent.json` per agent). Download
 * archives are pinned with the registry's SHA-256; npm packages install their current release.
 */
object AgentCatalog {
    private const val NODE = "apk add --no-progress nodejs npm"

    /** Downloads a registry archive for this phone's CPU, checks it, unpacks it and links [link] -> [path]. */
    private fun download(id: String, arm64: Pair<String, String>, x64: Pair<String, String>, path: String, link: String): String {
        val dir = "\$HOME/.locus-agents/$id"
        val unpack = if (arm64.first.endsWith(".zip")) "unzip -q -o \"$dir/pkg\" -d \"$dir\"" else "tar -xzf \"$dir/pkg\" -C \"$dir\""
        return listOf(
            "case \"\$(uname -m)\" in aarch64) U='${arm64.first}'; S='${arm64.second}' ;; x86_64) U='${x64.first}'; S='${x64.second}' ;; *) echo \"No build for \$(uname -m)\"; exit 1 ;; esac",
            "rm -rf \"$dir\" && mkdir -p \"$dir\"",
            "curl -fsSL -o \"$dir/pkg\" \"\$U\"",
            "echo \"\$S  $dir/pkg\" | sha256sum -c -",
            unpack,
            "rm -f \"$dir/pkg\"",
            "ln -sf \"$dir/$path\" /usr/local/bin/$link",
        ).joinToString("\n")
    }

    val builtIn: List<ExternalAgentSpec> = listOf(
        ExternalAgentSpec(
            id = "claude-acp",
            name = "Claude",
            command = "claude-agent-acp",
            binary = "claude-agent-acp",
            phoneInstall = listOf(
                // "On Alpine, install libgcc and libstdc++ first" (claude-agent-acp README).
                InstallStep(InstallStep.Kind.PACKAGES, "apk add --no-progress bash curl libgcc libstdc++ ripgrep"),
                InstallStep(
                    InstallStep.Kind.DOWNLOAD,
                    download(
                        "claude-acp",
                        "https://github.com/agentclientprotocol/claude-agent-acp/releases/download/v0.115.0/claude-agent-acp-linux-arm64-musl.tar.gz" to
                            "31d28fd9803e76c930b81cd6ee5d952e16041489d45a2c1c583b9deab6a00784",
                        "https://github.com/agentclientprotocol/claude-agent-acp/releases/download/v0.115.0/claude-agent-acp-linux-x64-musl.tar.gz" to
                            "92405cef603e45cf97f204a1db98c7aa31cf0c536fa15d142621fac26a819266",
                        "claude-agent-acp",
                        "claude-agent-acp",
                    ),
                ),
            ),
            // The adapter's own terminal sign-in (src/auth-methods.ts): `--cli auth login --claudeai`.
            signIn = "claude-agent-acp --cli auth login --claudeai",
            desktopInstall = "npm install -g @agentclientprotocol/claude-agent-acp",
            desktopSignIn = "claude auth login",
            prootRisk = true,
            source = "https://github.com/agentclientprotocol/claude-agent-acp",
        ),
        ExternalAgentSpec(
            id = "codex-acp",
            name = "Codex",
            command = "codex-acp",
            binary = "codex-acp",
            phoneInstall = listOf(
                InstallStep(InstallStep.Kind.PACKAGES, NODE),
                InstallStep(InstallStep.Kind.NPM, "npm install -g @agentclientprotocol/codex-acp"),
            ),
            // Codex signs in through ACP's authenticate (a ChatGPT login or an API key): the chat asks.
            signIn = null,
            desktopInstall = "npm install -g @agentclientprotocol/codex-acp",
            desktopSignIn = null,
            source = "https://github.com/agentclientprotocol/codex-acp",
        ),
        ExternalAgentSpec(
            id = "gemini",
            name = "Gemini CLI",
            command = "gemini --acp",
            binary = "gemini",
            phoneInstall = listOf(
                InstallStep(InstallStep.Kind.PACKAGES, NODE),
                InstallStep(InstallStep.Kind.NPM, "npm install -g @google/gemini-cli"),
            ),
            signIn = "gemini",
            desktopInstall = "npm install -g @google/gemini-cli",
            desktopSignIn = "gemini",
            source = "https://github.com/google-gemini/gemini-cli",
        ),
        ExternalAgentSpec(
            id = "opencode",
            name = "OpenCode",
            command = "opencode acp",
            binary = "opencode",
            phoneInstall = listOf(
                InstallStep(InstallStep.Kind.PACKAGES, "apk add --no-progress bash curl libgcc libstdc++ ripgrep"),
                InstallStep(
                    InstallStep.Kind.DOWNLOAD,
                    download(
                        "opencode",
                        "https://github.com/anomalyco/opencode/releases/download/v2.4.5/opencode-linux-arm64-musl.tar.gz" to
                            "77e69cecf73860933f9b6ef2f5950fb93c54a81ab8fa85908ca01f5167db9af5",
                        "https://github.com/anomalyco/opencode/releases/download/v2.4.5/opencode-linux-x64-musl.tar.gz" to
                            "1e6462599dc1ba45bd94a5c8a30b7a58939a1296ef801512f962cdd1758ed546",
                        "opencode",
                        "opencode",
                    ),
                ),
            ),
            signIn = "opencode auth login",
            desktopInstall = "curl -fsSL https://opencode.ai/v2/install | bash",
            desktopSignIn = "opencode auth login",
            prootRisk = true,
            source = "https://opencode.ai/docs/acp/",
        ),
        ExternalAgentSpec(
            id = "kiro",
            name = "Kiro CLI",
            command = "kiro-cli acp",
            binary = "kiro-cli",
            phoneInstall = listOf(
                InstallStep(InstallStep.Kind.PACKAGES, "apk add --no-progress curl unzip"),
                InstallStep(
                    InstallStep.Kind.DOWNLOAD,
                    download(
                        "kiro",
                        "https://prod.download.cli.kiro.dev/stable/3.8.2/kirocli-aarch64-linux-musl.zip" to
                            "29649dc29eaed38248d974d180682a1b41b96b64fc2b09ba365bdd23a9cdaa67",
                        "https://prod.download.cli.kiro.dev/stable/3.8.2/kirocli-x86_64-linux-musl.zip" to
                            "dcb4204a50cb0b643b3587667401fd00cc1e65b4940da750c1078a216a11f90a",
                        "kirocli/bin/kiro-cli",
                        "kiro-cli",
                    ),
                ),
            ),
            // A device flow: a link and a one-time code, so it works in a terminal without a browser.
            signIn = "kiro-cli login",
            desktopInstall = "https://kiro.dev/docs/getting-started/installation/",
            desktopSignIn = "kiro-cli login",
            source = "https://kiro.dev/docs/cli/acp/",
        ),
        ExternalAgentSpec(
            id = "github-copilot-cli",
            name = "GitHub Copilot",
            command = "copilot --acp",
            binary = "copilot",
            phoneInstall = listOf(
                InstallStep(InstallStep.Kind.PACKAGES, NODE),
                InstallStep(InstallStep.Kind.NPM, "npm install -g @github/copilot"),
            ),
            // `/login` doesn't work over ACP: sign in in the terminal first.
            signIn = "copilot",
            desktopInstall = "npm install -g @github/copilot",
            desktopSignIn = "copilot",
            source = "https://docs.github.com/en/copilot/reference/copilot-cli-reference/acp-server",
        ),
        ExternalAgentSpec(
            id = "antigravity-acp",
            name = "Antigravity",
            command = "agy acp",
            binary = "agy",
            // The registry ships glibc builds only: not for Alpine's musl, so desktop only.
            phoneInstall = null,
            signIn = null,
            desktopInstall = "https://antigravity.google/docs/install/?tab=cli",
            desktopSignIn = "agy",
            source = "https://antigravity.google/docs/ide/extensions",
        ),
    )

    fun find(id: String, custom: List<CustomAgent>): ExternalAgentSpec? =
        builtIn.firstOrNull { it.id == id } ?: custom.firstOrNull { it.id == id }?.let(ExternalAgentSpec::custom)
}
