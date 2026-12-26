package dev.locus.core.data.acp

import dev.locus.core.linux.AndroidPrograms
import dev.locus.core.model.CustomAgent
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * One step of installing an agent in Locus's Linux, shown as a row of the install sheet. [subject]: what the row
 * names, where [command] is a script rather than one readable line (an npm package: `name@version`).
 */
data class InstallStep(val kind: Kind, val command: String, val subject: String? = null) {
    enum class Kind {
        /** `apk add …`: Alpine packages the agent needs. */
        PACKAGES,

        /** `npm install -g` of one exact version's tarball from the npm registry, checked against its SHA-512 first. */
        NPM,

        /** A release archive, checked against its published checksum, unpacked and linked. */
        DOWNLOAD,

        /** One of the agent's own settings, changed with its own command for Locus's Linux. */
        SETTING,

        /**
         * Its `command` made to run the agent's JavaScript package with Alpine's Node, where the vendor's own
         * single-file build doesn't run under proot (Copilot).
         */
        NODE_LAUNCHER,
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

    /** The same on an SSH machine, where a login that needs a terminal gets one from SSH ([MachineProgram.begin]). */
    fun machineCommand(): String {
        val exports = env.map { (k, v) -> "export $k=${dev.locus.core.data.mcp.LocalLaunch.shellQuote(v)}" }
        return (exports + listOfNotNull(setup) + "exec $command").joinToString("\n")
    }

    companion object {
        /** Wide enough that no sign-in link is wrapped onto two lines. */
        const val TTY_COLUMNS = 1000
        const val TTY_ROWS = 50
    }
}

/**
 * An agent Locus knows how to start. [command] is the ACP launch as one shell line; [binary] is what
 * `command -v` looks for to tell whether it's installed. [phoneInstall] null: Locus doesn't install it in
 * its Linux (no build that runs there), so it runs on a desktop over SSH; with [phoneRestore] set, a copy
 * already there still runs on the phone ([phoneWithdrawn]).
 */
data class ExternalAgentSpec(
    val id: String,
    val name: String,
    val command: String,
    val binary: String,
    /** The steps that install it in Locus's Linux; null: not offered for install there ([phoneRestore]). */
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
    /**
     * The agent works without a sign-in (e.g. on its own free models). Locus's check ([credentialCheck]) still runs to
     * tell signed in from not, but "not signed in" never blocks a chat or asks the user to sign in.
     */
    val signInOptional: Boolean = false,
    /** On a Mac it keeps its sign-in in the Keychain, so [credentialCheck]'s missing file says nothing there. */
    val keychainOnMac: Boolean = false,
    /** Signs out on the phone: the vendor's own command, or removing its sign-in file where it has none. */
    val signOut: String? = null,
    /** Bun-built: may stop with "Bad system call" under proot on some phones. */
    val prootRisk: Boolean = false,
    /**
     * Variables the agent needs in Locus's Linux (not over SSH), set for its launch, its sign-in, its
     * sign-in check and its sign-out ([onPhone]). Flags and paths only, never a secret.
     */
    val phoneEnv: Map<String, String> = emptyMap(),
    /** The modes that work in Locus's Linux, for an agent whose others can't there; null: all of them. */
    val phoneModes: PhoneModes? = null,
    /** The source the commands were checked against. */
    val source: String,
    /** A custom agent the user added. */
    val custom: Boolean = false,
    /**
     * Puts the copy the home kept back after a Linux update (which keeps the home but not the rest of the system), instead
     * of downloading it again. It never deletes or downloads anything, and fails when there's no copy to put back. Without
     * [phoneInstall] too (no build for this phone), a copy already there keeps working ([phoneWithdrawn]).
     */
    val phoneRestore: String? = null,
    /** Its vendor's only build for phones is 64-bit ARM: on x86_64 it isn't offered for install ([AgentCatalog.builtInFor]). */
    val armOnly: Boolean = false,
    /** Its build for the phone is made for Android itself, so what starts it asks for Android's libraries ([inLinux]). */
    val androidBuild: Boolean = false,
    /** Its vendor said older versions stop working, or part of them; null: nothing known. */
    val oldest: OldestVersion? = null,
) {
    /** Runs [block], which starts this agent's program in Locus's Linux, with what its build needs there ([AndroidPrograms]). */
    internal suspend fun <T> inLinux(block: suspend () -> T): T = withContext(AndroidPrograms.element(androidBuild)) { block() }

    /** It runs in Locus's Linux: it installs there, or a copy put there before still does ([phoneWithdrawn]). */
    val runsOnPhone: Boolean get() = phoneInstall != null || phoneRestore != null

    /** Not installable on this phone (no build for its processor), but a copy already in Locus's Linux keeps working ([phoneRestore]). */
    val phoneWithdrawn: Boolean get() = phoneInstall == null && phoneRestore != null

    /** [command] as Locus's Linux runs it: [phoneEnv] exported first. */
    fun onPhone(command: String): String = exported(phoneEnv, command)

    private fun exported(env: Map<String, String>, command: String): String =
        env.entries.joinToString("") { (k, v) -> "export $k=${dev.locus.core.data.mcp.LocalLaunch.shellQuote(v)}; " } + command

    /** [credentialCheck] for a machine over SSH, which may be a Mac ([keychainOnMac]: a missing file is "can't tell" there). */
    val machineCheck: String?
        get() = credentialCheck?.let { check ->
            if (keychainOnMac) "( $check\n) && exit 0; [ \"\$(uname)\" = Darwin ] && exit 2; exit 1" else check
        }

    /** The launch line for [where]: with [phoneEnv] and [phoneModes]' variables on the phone, as it is over SSH. */
    fun launchCommand(where: ExternalWhere): String = if (where is ExternalWhere.Phone) onPhone(exported(phoneModes?.env?.invoke(where.cwd).orEmpty(), command)) else command

    /** The install steps as one script: stops at the first failure, says which step it ran. Null without [phoneInstall]. */
    fun installScript(): String? = phoneInstall?.let { steps ->
        buildString {
            appendLine("set -e")
            if (phoneEnv.isNotEmpty()) appendLine(onPhone("true"))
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

        /** The install script's exit code when the vendor no longer has the pinned version at its address. */
        const val GONE_EXIT = 44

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
 * (github.com/agentclientprotocol/registry, commit 1383681, its `agent.json` per agent). Versions were moved on
 * 2026-12-17 (registry commit 8ce2464, each vendor's own release page or manifest, and the changelogs in between;
 * docs/design/external-agents.md, "Versions"). Download archives are pinned with the published SHA-256 (SHA-512 where
 * the vendor publishes that); npm packages are pinned to one version and its tarball's SHA-512 ([NpmPackage]).
 */
object AgentCatalog {
    /** Node and npm for the npm-installed agents, and curl for [npmInstall]'s download. */
    private const val NODE = "apk add --no-progress nodejs npm curl"

    /**
     * One npm package at one exact version. [integrity] is the registry's `dist.integrity` for that version
     * (`sha512-<base64>`), copied as published. To move to a newer release: take `version` and `dist.integrity`
     * from `https://registry.npmjs.org/<name>/<version>` (or `/latest`) and replace both.
     */
    class NpmPackage(val name: String, val version: String, val integrity: String) {
        /** The registry's tarball for [version]: `<registry>/<name>/-/<name without scope>-<version>.tgz`. */
        val tarball: String get() = "https://registry.npmjs.org/$name/-/${name.substringAfterLast('/')}-$version.tgz"

        /** [integrity] as the hex digest `sha512sum -c` takes. */
        val sha512: String
            get() {
                require(integrity.startsWith("sha512-")) { "Only sha512 integrity is accepted: $integrity" }
                return java.util.Base64.getDecoder().decode(integrity.removePrefix("sha512-")).joinToString("") { "%02x".format(it) }
            }

        /** `name@version`, as npm writes it. */
        val spec: String get() = "$name@$version"

        /** What a desktop runs, the same version. */
        val desktopInstall: String get() = "npm install -g $spec"
    }

    // registry.npmjs.org/@agentclientprotocol/codex-acp/2.17.0, 2026-12-24. Not older: 2.17.0 is the first with the mode
    // Codex needs on the phone ([CODEX_PHONE_MODES]). It bundles Codex 0.179 (`@openai/codex` ^0.179.0).
    internal val CODEX_ACP = NpmPackage(
        "@agentclientprotocol/codex-acp",
        "2.17.0",
        "sha512-7Xnm2t5fqT2pU3TIzHA1Mck4mZj6yBHO+N0I0JssANxXnmAYG18YSG09BwoY055tFdTAJ+3GHi1RcxO4c1lREA==",
    )

    /**
     * What a thread has on the phone from the moment Codex opens it until its mode is set: the user is the reviewer, and
     * Read-only, whose sandbox can't start there, so a command only runs once the user allowed it outside the sandbox (or a
     * rule of theirs always allows it). A thread reopened from Full access keeps its own policy, which never asks, until
     * then: its commands start in that sandbox and fail. Not Host sandbox's own policy: Codex refuses `untrusted` in thread/start's config
     * (codex-rs/core/src/config/mod.rs at rust-v0.179.0), and it has no sandbox mode for "external" there.
     * Memories off: Codex would write them with a sub-agent that never asks and, in Host sandbox, has no sandbox
     * (codex-rs/memories/write/src/phase2.rs). They're off by default.
     * [cwd] and the folders above it untrusted, as Codex reads the settings of each and asks about each by its own path
     * (codex-rs/config/src/loader/mod.rs, `decision_for_dir`): codex-acp trusts a folder nobody decided about (src/CodexConfigOverride.ts, `sessionWorkspaceConfig`),
     * and then the folder's own `.codex` rules, hooks and servers would run without a question, whoever wrote them.
     * Codex doesn't load an untrusted folder's AGENTS.md either (codex-rs/core/src/agents_md.rs), so it's told to read it.
     */
    internal fun codexPhoneConfig(cwd: String): String = buildJsonObject {
        put("approval_policy", "on-request")
        put("approvals_reviewer", "user")
        put("sandbox_mode", "read-only")
        put("developer_instructions", CODEX_READ_AGENTS_MD)
        putJsonObject("features") { put("memories", false) }
        putJsonObject("projects") {
            generateSequence(cwd) { it.substringBeforeLast('/', "").ifEmpty { null } }.forEach { putJsonObject(it) { put("trust_level", "untrusted") } }
        }
    }.toString()

    private const val CODEX_READ_AGENTS_MD = "This project's AGENTS.md isn't loaded for you here. Before you work on the project, read AGENTS.override.md " +
        "or else AGENTS.md in the working folder, if there is one, and in each folder you change files in, and follow it as the project's instructions."

    /**
     * Codex's modes on the phone (#880). Its own sandbox (bubblewrap) can't start under proot since Codex 0.156.0, so
     * Read-only, Workspace access, Auto review and custom permission profiles can't run a command there. "Host sandbox"
     * (`external-sandbox`: approval policy `untrusted`, the user as reviewer) asks first and starts no sandbox; it's
     * offered with `CODEX_ACP_EXTERNAL_SANDBOX=true`, and `INITIAL_AGENT_MODE` makes it the adapter's mode for every
     * session, a saved one too (agentclientprotocol/codex-acp bcbec20f, src/AgentMode.ts, docs/permissions.md, read 2026-12-24).
     *
     * That is only the adapter's own state: Codex learns the mode when it's set ([PhoneModes.settle]). `CODEX_CONFIG` goes
     * with every thread/start and thread/resume; its sandbox and reviewer win over what the thread has on disk ([codexPhoneConfig]).
     *
     * The review commands run as a sub-agent that never asks (codex-rs/core/src/tasks/review.rs), so they go as messages.
     */
    private val CODEX_PHONE_MODES = PhoneModes(
        start = "external-sandbox",
        others = setOf("agent-full-access"),
        since = "2.17.0",
        env = { cwd -> mapOf("CODEX_ACP_EXTERNAL_SANDBOX" to "true", "INITIAL_AGENT_MODE" to "external-sandbox", "CODEX_CONFIG" to codexPhoneConfig(cwd)) },
        reviews = setOf("review", "review-branch", "review-commit"),
        reopened = "[Locus: $CODEX_READ_AGENTS_MD]",
    )

    // registry.npmjs.org/@github/copilot/latest, 2026-12-17. 1.0.122 was the version checked under proot; the package
    // keeps the same layout (npm-loader.js, the linuxmusl builds), which [COPILOT_ON_NODE] relies on.
    internal val COPILOT = NpmPackage(
        "@github/copilot",
        "1.0.128",
        "sha512-C7adydGy0vHs8Pf2B3h87cZVWGVoya8+Lgo9Ui3OisQ48nxSw9EbDsW8VkW+c28K69sy4CB3JiH7BHzJbhMoQw==",
    )

    /**
     * Copilot's own switch for its updates: "Disable automatic CLI updates and prevent a newer cached version from running
     * instead of the installed version" (`--no-auto-update`, and this variable; docs.github.com …/cli-command-reference, read
     * 2026-12-25). New versions come with Locus, checked under proot first.
     */
    private val COPILOT_ENV = mapOf("COPILOT_AUTO_UPDATE" to "false")

    // registry.npmjs.org/@google/gemini-cli/latest, 2026-12-17.
    internal val GEMINI_CLI = NpmPackage(
        "@google/gemini-cli",
        "0.74.0",
        "sha512-n/7qpoqgjdYHF3sgkldiYnkUy0Q6HbhcUJXQdxJ55X/luV8OsrIr+aEXP12+bp45tAw6iGprIU9WToTVE+LVaA==",
    )

    /**
     * Installs [pkg] the way [download] installs an archive: fetches its tarball from the registry, checks it
     * against the pinned SHA-512 (a mismatch stops the install), then `npm install -g` that file. The package's
     * own dependencies come from the registry at the versions its package.json allows, each checked by npm
     * against the registry's integrity. `--ignore-scripts`: no install script runs, the package's or a
     * dependency's. None of the three pinned packages has one (their `scripts` on the registry, 2026-12-17), nor
     * do Codex's and Copilot's platform builds; Gemini CLI's optional `node-pty` isn't built, which it runs without.
     */
    internal fun npmInstall(pkg: NpmPackage): String {
        val dir = "\$HOME/.locus-agents/npm"
        val file = "$dir/${pkg.name.substringAfterLast('/')}-${pkg.version}.tgz"
        return listOf(
            "rm -rf \"$dir\" && mkdir -p \"$dir\"",
            "curl -fsSL -o \"$file\" '${pkg.tarball}'",
            "echo \"${pkg.sha512}  $file\" | sha512sum -c -",
            "npm install -g --ignore-scripts --no-audit --no-fund \"$file\"",
            "rm -rf \"$dir\"",
        ).joinToString("\n")
    }

    /**
     * Sets `$@` to the Codex binary codex-acp bundles (`@openai/codex-linux-*`, a musl build: its `vendor/<target>/bin/codex`,
     * next to codex-acp or hoisted beside it), else `codex` on the PATH, else `codex-acp cli` (codex-acp src/CodexCli.ts).
     * Found, not hard-coded: the folder names carry the CPU and npm may hoist the package.
     */
    internal const val CODEX = "p=\$(readlink -f \"\$(command -v codex-acp)\" 2>/dev/null); set -- codex-acp cli; " +
        "command -v codex >/dev/null 2>&1 && set -- codex; " +
        "for f in \"\${p%/dist/*}\"/node_modules/@openai/codex-linux-*/vendor/*/bin/codex \"\${p%/@agentclientprotocol/*}\"/@openai/codex-linux-*/vendor/*/bin/codex; do " +
        "[ -n \"\$p\" ] && [ -x \"\$f\" ] && { set -- \"\$f\"; break; }; done"

    /**
     * Copilot on Alpine's Node instead of its own single-file build. npm's `copilot` starts
     * `@github/copilot-linuxmusl-arm64/copilot`, a Node single executable that under proot can't resolve Node-API
     * symbols ("Node-API symbol napi_… has not been loaded", then SIGABRT; checked on the owner's phone, 1.0.122). That
     * build unpacks its JavaScript package to `~/.cache/copilot/pkg/<platform>/<version>` on its first run, even for
     * `--version` (2 s, offline), and that package runs fine on Alpine's `node`, login and `--acp` included. So: unpack it
     * once, then make `copilot` a script that runs the pinned version ([COPILOT]) with `/usr/bin/node`, or the newest
     * unpacked one when that's gone, or npm's loader when there's none. It doesn't update itself ([COPILOT_ENV]).
     */
    internal val COPILOT_ON_NODE = "copilot --version >/dev/null 2>&1 || true\n" +
        "rm -f /usr/local/bin/copilot\n" +
        "cat > /usr/local/bin/copilot <<'LOCUS_EOF'\n" +
        "#!/bin/sh\n" +
        COPILOT_ENV.entries.joinToString("") { (k, v) -> "export $k=$v\n" } +
        "f=\$(ls -d \"\$HOME\"/.cache/copilot/pkg/linuxmusl-*/${COPILOT.version}/index.js 2>/dev/null | tail -n 1)\n" +
        "[ -n \"\$f\" ] || f=\$(ls -d \"\$HOME\"/.cache/copilot/pkg/linuxmusl-*/*/index.js 2>/dev/null | sort -V | tail -n 1)\n" +
        "if [ -n \"\$f\" ]; then exec /usr/bin/node \"\$f\" \"\$@\"; fi\n" +
        "exec /usr/bin/node /usr/local/lib/node_modules/@github/copilot/npm-loader.js \"\$@\"\n" +
        "LOCUS_EOF\n" +
        "chmod 755 /usr/local/bin/copilot\n" +
        "ls -d \"\$HOME\"/.cache/copilot/pkg/linuxmusl-*/*/index.js >/dev/null"

    /**
     * Sets `security.auth.selectedType` to "oauth-personal" in Gemini CLI's user settings, keeping the rest,
     * so its start-up runs the Google sign-in (with Node, which Gemini CLI itself needs). A settings file
     * that isn't plain JSON is left alone and the sign-in stops with that message (the terminal is the way then).
     */
    private const val GEMINI_PICK_GOOGLE = "d=\"\${GEMINI_CLI_HOME:-\$HOME}/.gemini\"; mkdir -p \"\$d\" && " +
        "node -e 'const fs=require(\"fs\");const f=process.argv[1];let s={};if(fs.existsSync(f)){try{s=JSON.parse(fs.readFileSync(f,\"utf8\"))}catch(e){console.error(\"Locus left \"+f+\" as it is: it is not plain JSON.\");process.exit(3)}}" +
        "s.security=s.security||{};s.security.auth=s.security.auth||{};s.security.auth.selectedType=\"oauth-personal\";" +
        "fs.writeFileSync(f,JSON.stringify(s,null,2))' \"\$d/settings.json\" || exit 3"

    /**
     * Downloads a release archive for this phone's CPU, checks it against its published checksum ([sum]:
     * `sha256sum`, or `sha512sum` where the vendor publishes SHA-512), unpacks it and links [link] -> [path].
     */
    private fun download(id: String, arm64: Pair<String, String>, x64: Pair<String, String>, path: String, link: String, sum: String = "sha256sum"): String {
        val dir = "\$HOME/.locus-agents/$id"
        val unpack = if (arm64.first.endsWith(".zip")) "unzip -q -o \"$dir/pkg\" -d \"$dir\"" else "tar -xzf \"$dir/pkg\" -C \"$dir\""
        return listOf(
            "case \"\$(uname -m)\" in aarch64) U='${arm64.first}'; S='${arm64.second}' ;; x86_64) U='${x64.first}'; S='${x64.second}' ;; *) echo \"No build for \$(uname -m)\"; exit 1 ;; esac",
            "rm -rf \"$dir\" && mkdir -p \"$dir\"",
            "curl -fsSL -o \"$dir/pkg\" \"\$U\"",
            "echo \"\$S  $dir/pkg\" | $sum -c -",
            unpack,
            "rm -f \"$dir/pkg\"",
            "ln -sf \"$dir/$path\" /usr/local/bin/$link",
        ).joinToString("\n")
    }

    /**
     * Installs a build made for Android itself (Bionic, not Alpine's musl), for a vendor with no other build that runs in
     * Locus's Linux: Google's for Termux. Unlike [download] it's made ready beside whatever is there ([AGY_ANDROID] with
     * `.new`): downloaded, checked against its published SHA-512, unpacked and started once with `--version`. Only then does
     * it take its place, so a failed install never costs a copy that works. 64-bit ARM only ([ExternalAgentSpec.armOnly]).
     */
    private fun downloadAndroid(id: String, arm64: Pair<String, String>): String {
        val dir = "\$HOME/.locus-agents/$id"
        val new = "$dir.new"
        return listOf(
            "[ \"\$(uname -m)\" = aarch64 ] || { echo \"No build for \$(uname -m)\"; exit 1; }",
            "trap 'rm -rf \"$new\"' EXIT",
            "rm -rf \"$new\" && mkdir -p \"$new\"",
            "code=\$(curl -sSL -o \"$new/pkg\" -w '%{http_code}' '${arm64.first}')",
            // Google has removed builds before (#780): said as such, not as a failed download.
            "case \"\$code\" in 403|404|410) echo \"Google no longer has this version of Antigravity at its address (HTTP \$code).\"; exit ${ExternalAgentSpec.GONE_EXIT} ;; " +
                "200) ;; *) echo \"The download failed (HTTP \$code).\"; exit 1 ;; esac",
            "echo \"${arm64.second}  $new/pkg\" | sha512sum -c -",
            "tar -xzf \"$new/pkg\" -C \"$new\"",
            "rm -f \"$new/pkg\"",
            "cat > \"$new/agy\" <<'LOCUS_EOF'\n$AGY_LAUNCHER\nLOCUS_EOF",
            "chmod 755 \"$new/agy\" \"$new/antigravity\"",
            "out=\$(GODEBUG=netdns=go \"$new/antigravity\" --version 2>&1) || { echo \"\$out\"; echo \"Antigravity doesn't start on this phone.\"; exit 1; }",
            "rm -rf \"$dir\" && mv \"$new\" \"$dir\"",
            "touch \"\$HOME/${AndroidPrograms.MARK}\"",
            "ln -sf \"$dir/agy\" /usr/local/bin/agy",
            // The old musl copy, now that the new one is in place.
            "rm -rf \"\$HOME/.locus-agents/agy\"",
        ).joinToString("\n")
    }

    /** Where Google's Android build of Antigravity goes, under ~/.locus-agents; the musl copies from before #780 are in `agy`. */
    private const val AGY_ANDROID = "agy-android"

    /**
     * What `agy` runs for the Android build. `netdns=go`: Go programs on Android ask Android's own resolver, which Linux
     * programs can't reach ("lookup localhost: no such host"); Go's own reads /etc/resolv.conf and /etc/hosts. Its
     * self-update is off (the switch is in its binary, undocumented): it would replace the checked build in the background.
     * Without Android's linker (a launch that didn't ask for it, [AndroidPrograms]) sh would only say "not found".
     */
    private const val AGY_LAUNCHER = "#!/bin/sh\n" +
        "if [ ! -s /system/bin/linker64 ]; then echo \"Antigravity can't start from here. Use a chat with it in Locus, or a terminal opened after it was installed.\" >&2; exit 126; fi\n" +
        "export GODEBUG=netdns=go AGY_CLI_DISABLE_AUTO_UPDATE=true\n" +
        "exec \"\$HOME/.locus-agents/$AGY_ANDROID/antigravity\" \"\$@\""

    /**
     * Puts back Antigravity's link after a Linux update: its files stay in the home, only /usr/local/bin/agy goes with the
     * old system. The Android build if it's there, else a musl copy from before #780. Deletes and downloads nothing; with
     * neither there it says so and fails.
     */
    internal const val AGY_RELINK = "for f in \"\$HOME/.locus-agents/$AGY_ANDROID/agy\" \"\$HOME/.locus-agents/agy/antigravity\"; do\n" +
        "if [ -x \"\$f\" ]; then ln -sf \"\$f\" /usr/local/bin/agy; exit; fi\n" +
        "done\n" +
        "echo \"Antigravity isn't in \$HOME/.locus-agents.\" >&2; exit 1"

    /** The agents Locus offers, as this phone's processor allows ([builtInFor]). */
    val builtIn: List<ExternalAgentSpec> by lazy { builtInFor(X86_PHONE) }

    /** The agents on a phone with an [x86] processor or not: one with only an ARM build isn't offered for install on x86. */
    fun builtInFor(x86: Boolean): List<ExternalAgentSpec> = if (x86) all.map { if (it.armOnly) it.copy(phoneInstall = null) else it } else all

    /** An x86_64 Android device (an emulator, a Chromebook); false on the JVMs the tests run on. */
    private val X86_PHONE = System.getProperty("java.vm.name") == "Dalvik" && System.getProperty("os.arch") == "x86_64"

    private val all: List<ExternalAgentSpec> = listOf(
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
                        "https://github.com/agentclientprotocol/claude-agent-acp/releases/download/v0.118.1/claude-agent-acp-linux-arm64-musl.tar.gz" to
                            "61078c8cdcb82e9ace63b7ab7ba6910e2b5d526069ca95c0ab8615f3d93d771b",
                        "https://github.com/agentclientprotocol/claude-agent-acp/releases/download/v0.118.1/claude-agent-acp-linux-x64-musl.tar.gz" to
                            "a8da9bcf2ef1d717641e1f81a1a5b68747affe0fa0c4271a2a14eed629fd833c",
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
            desktopSignIn = "claude-agent-acp --cli auth login --claudeai",
            // "On macOS, credentials are stored in the encrypted macOS Keychain" (code.claude.com/docs/en/authentication).
            keychainOnMac = true,
            prootRisk = true,
            source = "https://github.com/agentclientprotocol/claude-agent-acp",
            // The vendor asks for Claude Code 2.1.345 or Agent SDK 0.3.345. The agent reports neither, only the adapter's own
            // version, and each adapter release pins one SDK: 0.117.1 has 0.3.341, 0.118.0 the first new enough, 0.3.347.
            oldest = OldestVersion(
                version = "0.118.0",
                from = java.time.LocalDate.of(2027, java.time.Month.FEBRUARY, 16),
                why = OldestVersion.Why.AUTO_MODE,
                source = "https://claude.com/changelog/auto-mode-changes-february-16",
            ),
        ),
        ExternalAgentSpec(
            id = "codex-acp",
            name = "Codex",
            command = "codex-acp",
            binary = "codex-acp",
            phoneInstall = listOf(
                InstallStep(InstallStep.Kind.PACKAGES, NODE),
                InstallStep(InstallStep.Kind.NPM, npmInstall(CODEX_ACP), CODEX_ACP.spec),
            ),
            // The device-code login prints a link and a one-time code (codex-rs/login/src/device_code_auth.rs), for a phone
            // without a localhost browser. Run by the Codex binary codex-acp bundles ([CODEX]): through `codex-acp cli` it
            // printed nothing for 25 s on the phone, while the binary itself printed the link and code at once.
            signIn = "codex-acp cli login --device-auth",
            login = AgentLogin(
                command = "\"\$@\" login --device-auth",
                source = "https://github.com/openai/codex/blob/d280a5008143790a9bd682eea95ae4ada5fd4d1f/codex-rs/login/src/device_code_auth.rs#L149-L163",
                setup = CODEX,
            ),
            // Credentials go to \$CODEX_HOME/auth.json by default (codex-rs/config/src/types.rs AuthCredentialsStoreMode::File).
            credentialCheck = "test -s \"\${CODEX_HOME:-\$HOME/.codex}/auth.json\"",
            signOut = "$CODEX\nexec \"\$@\" logout",
            desktopInstall = CODEX_ACP.desktopInstall,
            desktopSignIn = "codex login",
            // Not over SSH: there its own sandbox works.
            phoneModes = CODEX_PHONE_MODES,
            source = "https://github.com/agentclientprotocol/codex-acp",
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
                        "https://github.com/anomalyco/opencode/releases/download/v2.5.1/opencode-linux-arm64-musl.tar.gz" to
                            "befa94dd732dbb13cfc10c01bb5c84cba25885ee82b4fa8edf656d6958ff96d7",
                        "https://github.com/anomalyco/opencode/releases/download/v2.5.1/opencode-linux-x64-musl.tar.gz" to
                            "f63eb18f629813fa5a79585c054964bbb85d28423a70ca2602d1949b43c16ed2",
                        "opencode",
                        "opencode",
                    ),
                ),
            ),
            signIn = "opencode auth login",
            // Its login asks which provider first, a picker that needs the terminal (packages/cli/src/ui/prompt.ts): no sheet.
            // `auth list` says "No authenticated integrations" when there are none (packages/cli/src/commands/handlers/auth/list.ts).
            // Its stored keys are in ~/.local/share/opencode/auth.json (opencode.ai/docs/providers): there, it's signed in without
            // starting opencode (about 6 s on a phone); otherwise `auth list` decides, as it also counts keys from the environment.
            credentialCheck = "test -s \"\${XDG_DATA_HOME:-\$HOME/.local/share}/opencode/auth.json\" && exit 0; " +
                "out=\$(opencode auth list 2>/dev/null) || exit 2; printf '%s' \"\$out\" | grep -q 'No authenticated integrations' && exit 1; exit 0",
            // It works without a sign-in (anomalyco/opencode v2.5.1): with no key and no Console sign-in, its `opencode`
            // provider runs with the "public" key and only its free models (packages/core/src/plugin/provider/opencode.ts;
            // OPENCODE_DISABLE_FREE_MODELS=1 turns that off). Its ACP `authenticate` does nothing and session/new only needs
            // a model (packages/cli/src/acp/service.ts); with none it fails "No models are available" as -32603, not
            // auth_required (packages/cli/src/acp/catalog.ts, error.ts). Free models are offered for a limited time,
            // some with daily limits (opencode.ai/docs/zen).
            signInOptional = true,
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
                // nodejs: Kiro's ACP engine runs on Node, and the Node it downloads for itself is a glibc build that dies on
                // Alpine ("terminate called after throwing an instance of 'std::system_error'"): Alpine's own is used ([phoneEnv]).
                InstallStep(InstallStep.Kind.PACKAGES, "apk add --no-progress curl unzip nodejs"),
                InstallStep(
                    InstallStep.Kind.DOWNLOAD,
                    download(
                        "kiro",
                        // Kiro's own manifest (prod.download.cli.kiro.dev/stable/latest/manifest.json, 3.11.1) and each zip's .sha256.
                        "https://prod.download.cli.kiro.dev/stable/3.11.1/kirocli-aarch64-linux-musl.zip" to
                            "b19d27e7dea45ee219a45482c7a9bd05f34bc3565f0d4270581db9ba768b5f70",
                        "https://prod.download.cli.kiro.dev/stable/3.11.1/kirocli-x86_64-linux-musl.zip" to
                            "4781b579158acaaeaf7b102cadbfc19260237bedfe5524262fec092e9362cf19",
                        "kirocli/bin/kiro-cli",
                        "kiro-cli",
                    ),
                ),
                // Locus's Linux runs everything as a fake root, so Kiro warns about root on every start, on stderr, which
                // would crowd the agent's own errors out of the chat's banner (`Hide this warning:` line in its binary).
                InstallStep(InstallStep.Kind.SETTING, "kiro-cli settings app.warnOnElevatedPrivileges false || true"),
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
            // The page's own command for macOS and Linux (kiro.dev/docs/getting-started/installation/, read 2026-12-23).
            desktopInstall = "curl -fsSL https://cli.kiro.dev/install | bash",
            desktopSignIn = "kiro-cli login",
            // `KIRO_KAS_NODE_PATH` picks the Node its v3 engine runs on ("Cannot resolve the node binary for the v3 engine:
            // KIRO_KAS_NODE_PATH is not set…", kiro-cli 3.8.2's binary). Replacing its own Node doesn't last: it fetches it again.
            phoneEnv = mapOf("KIRO_KAS_NODE_PATH" to "/usr/bin/node"),
            source = "https://kiro.dev/docs/cli/acp/",
        ),
        ExternalAgentSpec(
            id = "github-copilot-cli",
            name = "GitHub Copilot",
            command = "copilot --acp",
            binary = "copilot",
            phoneInstall = listOf(
                InstallStep(InstallStep.Kind.PACKAGES, NODE),
                // The launcher script below takes npm's place at /usr/local/bin/copilot, where npm won't write over it again.
                InstallStep(InstallStep.Kind.NPM, "rm -f /usr/local/bin/copilot\n" + npmInstall(COPILOT), COPILOT.spec),
                InstallStep(InstallStep.Kind.NODE_LAUNCHER, COPILOT_ON_NODE),
            ),
            // `copilot login` with `--device-code` (docs.github.com …/cli-command-reference): a link and a code. It may
            // ask to keep the token in a plain file when there's no keyring, a question the sheet shows with Yes and No.
            signIn = "copilot login --device-code",
            login = AgentLogin(
                command = "copilot login --device-code",
                source = "https://docs.github.com/en/copilot/how-tos/copilot-cli/set-up-copilot-cli/authenticate-copilot-cli",
                tty = true,
            ),
            // `copilot login` lists the account under "loggedInUsers" in ~/.copilot/config.json (\$COPILOT_HOME), with the token
            // there or in a keyring (seen on the phone after a device-code sign-in). No listed account is signed out.
            credentialCheck = "f=\"\${COPILOT_HOME:-\$HOME/.copilot}/config.json\"; test -s \"\$f\" || exit 1; " +
                "tr -d ' \\t\\r\\n' < \"\$f\" | grep -q '\"loggedInUsers\":\\[{' && exit 0; exit 1",
            // For the launcher script an earlier version of Locus wrote as well.
            phoneEnv = COPILOT_ENV,
            desktopInstall = COPILOT.desktopInstall,
            desktopSignIn = "copilot login",
            source = "https://docs.github.com/en/copilot/reference/copilot-cli-reference/acp-server",
        ),
        ExternalAgentSpec(
            id = "antigravity-acp",
            name = "Antigravity",
            command = "agy acp",
            binary = "agy",
            // Google has no build for Alpine (its musl ones were removed by 2026-12-22, #780), but one for Android, meant for
            // Termux: manifests/android_arm64.json, 1.6.4, URL and SHA-512 as published, read 2026-12-24. There's none for
            // x86_64 (android_amd64.json answers 404). A musl copy from before keeps working ([AGY_RELINK]).
            phoneInstall = listOf(
                InstallStep(InstallStep.Kind.PACKAGES, "apk add --no-progress curl tar"),
                InstallStep(
                    InstallStep.Kind.DOWNLOAD,
                    downloadAndroid(
                        "agy-android", // AGY_ANDROID; a literal, as tools/pinned_downloads.py reads it
                        "https://storage.googleapis.com/antigravity-public/antigravity-cli/1.6.4-4620199824064512/android-arm/cli_android_arm64.tar.gz" to
                            "9aa1b708783fe366e88b275c5bcfad0be29860e1b21bdb5e2e785a883f5af02bfed51e62b6fb4e79cd47af617ccbfa8974096efde271b38125ba9bd1d51651fc",
                    ),
                ),
            ),
            phoneRestore = AGY_RELINK,
            armOnly = true,
            androidBuild = true,
            // ACP's own terminal sign-in: `agy acp --login` ("Log in with Google interactively, then exit (ACP terminal auth)",
            // `agy acp --help`; the `terminal-login` method its initialize lists). It prints a Google link and reads back the
            // code the page shows ("Then paste the authorization code, or the full URL of the page you land on").
            signIn = "agy acp --login",
            login = AgentLogin(
                command = "agy acp --login",
                source = "https://antigravity.google/docs/cli/acp",
                pasteBack = true,
            ),
            // `agy usage` needs a sign-in: without one it says "Please sign in to view account usage" and exits 1. It asks Google
            // (about 7 s on a phone), so a sign-in kept in a file, as on the phone (no keyring), answers first: after
            // `agy acp --login`, ~/.gemini/antigravity-cli/antigravity-oauth-token holds it (seen with agy 1.5.26).
            credentialCheck = "test -s \"\$HOME/.gemini/antigravity-cli/antigravity-oauth-token\" && exit 0; " +
                "out=\$(agy usage </dev/null 2>&1); c=\$?; [ \$c -eq 0 ] && exit 0; " +
                "printf '%s' \"\$out\" | grep -qi 'sign in' && exit 1; exit 2",
            desktopInstall = "curl -fsSL https://antigravity.google/cli/install.sh | bash",
            desktopSignIn = "agy acp --login",
            source = "https://antigravity.google/docs/cli/acp",
        ),
    )

    /**
     * Agents no longer offered but still found by id, so their chats stay readable and can go on: Gemini CLI, replaced
     * by Antigravity (Google's successor to it) on 2026-12-08.
     */
    val legacy: List<ExternalAgentSpec> = listOf(
        ExternalAgentSpec(
            id = "gemini",
            name = "Gemini CLI",
            command = "gemini --acp",
            binary = "gemini",
            phoneInstall = listOf(
                InstallStep(InstallStep.Kind.PACKAGES, NODE),
                InstallStep(InstallStep.Kind.NPM, npmInstall(GEMINI_CLI), GEMINI_CLI.spec),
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
            desktopInstall = GEMINI_CLI.desktopInstall,
            desktopSignIn = "gemini",
            source = "https://github.com/google-gemini/gemini-cli",
        ),
    )

    fun find(id: String, custom: List<CustomAgent>): ExternalAgentSpec? =
        builtIn.firstOrNull { it.id == id } ?: legacy.firstOrNull { it.id == id } ?: custom.firstOrNull { it.id == id }?.let(ExternalAgentSpec::custom)
}
