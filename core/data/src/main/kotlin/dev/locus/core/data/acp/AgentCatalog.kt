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
 * How Locus signs an agent in on the phone without the terminal (docs/design/external-agents.md,
 * "Signing in"): the vendor's own login [command], run hidden in Locus's Linux ([AgentSignIns]).
 * [tty]: it needs a terminal (an Ink app, a readline prompt), so it runs under util-linux `script`
 * with a wide window (a link isn't wrapped). [env]: flags only (NO_BROWSER), never a secret.
 * [pasteBack]: the vendor's page may end with a code to paste back into the command, so the sheet
 * offers a box for it as soon as the link is shown. [setup]: run first, e.g. choosing the sign-in
 * method in the agent's own settings when its login has no command of its own.
 */
data class AgentLogin(
    val command: String,
    val source: String,
    val tty: Boolean = false,
    val env: Map<String, String> = emptyMap(),
    val pasteBack: Boolean = false,
    val setup: String? = null,
) {
    /** The whole shell line [AgentSignIns] starts. */
    fun shellCommand(): String {
        val run = if (tty) {
            // `script` is in util-linux-misc, not in Alpine's busybox; added once, the first time a terminal is needed.
            "command -v script >/dev/null 2>&1 || apk add --no-progress util-linux-misc >/dev/null 2>&1\n" +
                "exec script -qfec ${dev.locus.core.data.mcp.LocalLaunch.shellQuote("stty cols $TTY_COLUMNS rows $TTY_ROWS 2>/dev/null; exec $command")} /dev/null"
        } else {
            "exec $command"
        }
        return listOfNotNull(setup, run).joinToString("\n")
    }

    companion object {
        /** Wide enough that no sign-in link is wrapped onto two lines. */
        const val TTY_COLUMNS = 1000
        const val TTY_ROWS = 50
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
    /** Signing in on the phone with a sheet instead of the terminal; null: the terminal ([signIn]) or the agent's ACP methods. */
    val login: AgentLogin? = null,
    /**
     * A shell test, run in Locus's Linux, that exits 0 when the agent's sign-in is in place, 1 when it
     * isn't, anything else when it can't tell (e.g. the user chose an API key). Only asks whether the
     * file exists: Locus never reads it. Null: no check.
     */
    val credentialCheck: String? = null,
    /** Signs out on the phone: the vendor's own command, or removing its sign-in file where it has none. */
    val signOut: String? = null,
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

    /**
     * Sets `security.auth.selectedType` to "oauth-personal" in Gemini CLI's user settings, keeping the rest,
     * so its start-up runs the Google sign-in (with Node, which Gemini CLI itself needs). A settings file
     * that isn't plain JSON is left alone and the sign-in stops with that message (the terminal is the way then).
     */
    private const val GEMINI_PICK_GOOGLE = "d=\"\${GEMINI_CLI_HOME:-\$HOME}/.gemini\"; mkdir -p \"\$d\" && " +
        "node -e 'const fs=require(\"fs\");const f=process.argv[1];let s={};if(fs.existsSync(f)){try{s=JSON.parse(fs.readFileSync(f,\"utf8\"))}catch(e){console.error(\"Locus left \"+f+\" as it is: it is not plain JSON.\");process.exit(3)}}" +
        "s.security=s.security||{};s.security.auth=s.security.auth||{};s.security.auth.selectedType=\"oauth-personal\";" +
        "fs.writeFileSync(f,JSON.stringify(s,null,2))' \"\$d/settings.json\" || exit 3"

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
            // `--cli` runs the bundled Claude Code (claude-agent-acp src/index.ts); `claude auth login` reads a code
            // pasted on stdin when the browser can't reach its localhost callback (code.claude.com/docs/en/authentication).
            login = AgentLogin(
                command = "claude-agent-acp --cli auth login --claudeai",
                source = "https://github.com/agentclientprotocol/claude-agent-acp/blob/af40e384d873fcf0d7fc19371138c6e644b79248/src/auth-methods.ts#L47-L81",
                tty = true,
                pasteBack = true,
            ),
            // "~/.claude/.credentials.json (or under \$CLAUDE_CONFIG_DIR)" (code.claude.com/docs/en/authentication#credential-management).
            credentialCheck = "test -s \"\${CLAUDE_CONFIG_DIR:-\$HOME/.claude}/.credentials.json\"",
            signOut = "claude-agent-acp --cli auth logout",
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
            // `codex-acp cli …` runs the bundled Codex CLI (codex-acp src/index.ts, src/CodexCli.ts): its device-code login
            // prints a link and a one-time code (codex-rs/login/src/device_code_auth.rs), for a phone without a localhost browser.
            signIn = "codex-acp cli login --device-auth",
            login = AgentLogin(
                command = "codex-acp cli login --device-auth",
                source = "https://github.com/openai/codex/blob/d280a5008143790a9bd682eea95ae4ada5fd4d1f/codex-rs/login/src/device_code_auth.rs#L149-L163",
            ),
            // Credentials go to \$CODEX_HOME/auth.json by default (codex-rs/config/src/types.rs AuthCredentialsStoreMode::File).
            credentialCheck = "test -s \"\${CODEX_HOME:-\$HOME/.codex}/auth.json\"",
            signOut = "codex-acp cli logout",
            desktopInstall = "npm install -g @agentclientprotocol/codex-acp",
            desktopSignIn = "codex login",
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
            // No login command: with NO_BROWSER the Google sign-in prints a link and reads the code the page shows
            // (packages/core/src/code_assist/oauth2.ts, authWithUserCode). It runs at start-up once the settings pick
            // "oauth-personal", before ACP begins (packages/cli/src/gemini.tsx); it stays running, so the sign-in
            // file appearing is what says it worked.
            login = AgentLogin(
                command = "gemini --acp",
                source = "https://github.com/google-gemini/gemini-cli/blob/47337ee168e88a99efc7a3f88fefcb539156d9e6/packages/core/src/code_assist/oauth2.ts#L441-L491",
                tty = true,
                env = mapOf("NO_BROWSER" to "true"),
                pasteBack = true,
                setup = GEMINI_PICK_GOOGLE,
            ),
            // oauth_creds.json under \$GEMINI_CLI_HOME or ~ (oauth2.ts, storage.ts); another method chosen in the settings: can't tell.
            credentialCheck = "d=\"\${GEMINI_CLI_HOME:-\$HOME}/.gemini\"; test -s \"\$d/oauth_creds.json\" && exit 0; " +
                "grep -qE '\"selectedType\"[[:space:]]*:[[:space:]]*\"(gemini-api-key|vertex-ai|gateway|compute-default-credentials)\"' \"\$d/settings.json\" 2>/dev/null && exit 2; exit 1",
            // What the CLI's own `/auth signout` deletes (packages/cli/src/ui/commands/authCommand.ts); it has no command for it.
            signOut = "rm -f \"\${GEMINI_CLI_HOME:-\$HOME}/.gemini/oauth_creds.json\"",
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
            // Its login asks which provider first, a picker that needs the terminal (packages/cli/src/ui/prompt.ts): no sheet.
            // `auth list` says "No authenticated integrations" when there are none (packages/cli/src/commands/handlers/auth/list.ts).
            credentialCheck = "out=\$(opencode auth list 2>/dev/null) || exit 2; printf '%s' \"\$out\" | grep -q 'No authenticated integrations' && exit 1; exit 0",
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
            // A device flow: a link and a one-time code (kiro.dev/docs/reference/cli-commands/, `--use-device-flow`).
            signIn = "kiro-cli login --use-device-flow",
            login = AgentLogin(
                command = "kiro-cli login --use-device-flow",
                source = "https://kiro.dev/docs/reference/cli-commands/",
            ),
            // `whoami` exits 1 with "Not logged in" (Amazon Q Developer CLI, which Kiro CLI comes from: crates/chat-cli/src/cli/user.rs).
            credentialCheck = "kiro-cli whoami >/dev/null 2>&1; c=\$?; [ \$c -le 1 ] && exit \$c; exit 2",
            signOut = "kiro-cli logout",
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
            // `copilot login` with `--device-code` (docs.github.com …/cli-command-reference): a link and a code. It may
            // ask to keep the token in a plain file when there's no keyring, a question the sheet shows with Yes and No.
            signIn = "copilot login --device-code",
            login = AgentLogin(
                command = "copilot login --device-code",
                source = "https://docs.github.com/en/copilot/how-tos/copilot-cli/set-up-copilot-cli/authenticate-copilot-cli",
                tty = true,
            ),
            // No check: its token may be in a keyring or in ~/.copilot/config.json beside its settings; its ACP says "auth required".
            desktopInstall = "npm install -g @github/copilot",
            desktopSignIn = "copilot login",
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
