package dev.locus.feature.library

import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.MainButton
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.restore.LeftOutOfBackup
import dev.locus.core.data.mcp.LocalMcpHealth
import dev.locus.core.data.repository.ConnectorEntry
import dev.locus.core.designsystem.PasswordField
import dev.locus.core.designsystem.FixWithAgentButton
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.rememberTypedSecret
import dev.locus.core.designsystem.Sizes
import dev.locus.core.agent.home.Connector
import dev.locus.core.data.mcp.LocalLaunch
import dev.locus.core.model.FixRequest
import dev.locus.core.ui.displayName

/**
 * A known-good local server, offered as a hint. Picking one fills the form; nothing is installed. [nameRes] and
 * [needsRes] are [name] and [needs] in the app's language, where they are words.
 */
internal data class LocalMcpExample(
    val name: String,
    val command: String,
    val needs: String,
    @param:StringRes val nameRes: Int? = null,
    @param:StringRes val needsRes: Int? = null,
) {
    fun nameIn(r: Resources): String = nameRes?.let(r::getString) ?: name

    fun needsIn(r: Resources): String = needsRes?.let(r::getString) ?: needs
}

internal val LOCAL_MCP_EXAMPLES = listOf(
    LocalMcpExample("Files", "npx -y @modelcontextprotocol/server-filesystem /workspace", "Node.js: apk add nodejs npm", R.string.library_localmcp_example_files),
    LocalMcpExample("Memory", "npx -y @modelcontextprotocol/server-memory", "Node.js: apk add nodejs npm", R.string.library_localmcp_example_memory),
    LocalMcpExample("Fetch", "uvx mcp-server-fetch", "uv: apk add uv", R.string.library_localmcp_example_fetch),
    LocalMcpExample("Git", "uvx mcp-server-git --repository /workspace", "uv and git: apk add uv git", needsRes = R.string.library_localmcp_example_git_needs),
)

/** The local-server part of the Add an MCP server sheet. */
internal class LocalMcpForm {
    var command by mutableStateOf("")
    var args by mutableStateOf("")
    val env = mutableStateListOf<Pair<String, String>>()

    fun argList() = args.lines().map { it.trim() }.filter { it.isNotEmpty() }
    fun envPairs() = env.filter { it.first.isNotBlank() }.map { it.first.trim() to it.second }

    /** Anything typed in it yet, for the sheet's "Discard your changes?" (#554). */
    val touched: Boolean
        get() = command.isNotBlank() || args.isNotBlank() || env.any { (k, v) -> k.isNotBlank() || v.isNotBlank() }

    val isValid: Boolean
        get() = command.isNotBlank() && '\n' !in command &&
            env.all { (k, v) -> k.isBlank() || (ENV_NAME.matches(k.trim()) && v.isNotBlank()) } &&
            envPairs().map { it.first }.distinct().size == envPairs().size

    companion object {
        private val ENV_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]{0,63}$")

        /**
         * Keeps the form across rotation: command, arguments, then each variable's name. The values are secrets and
         * stay out of saved state (#595): they come back from [values] (see [encodeValues]) when it holds one per row.
         */
        fun saver(values: MutableState<String>) = listSaver<LocalMcpForm, String>(
            save = { f ->
                // The values go to memory at the same moment the names go to saved state, so the two always match.
                values.value = encodeValues(f.env.map { it.second })
                listOf(f.command, f.args) + f.env.map { it.first }
            },
            restore = { saved ->
                LocalMcpForm().apply {
                    command = saved[0]
                    args = saved[1]
                    val names = saved.drop(2)
                    val kept = decodeValues(values.value)?.takeIf { it.size == names.size }
                    names.forEachIndexed { i, name -> env.add(name to kept?.get(i).orEmpty()) }
                }
            },
        )

        /** The variables' values in one string, each as its length, a colon and the value. */
        fun encodeValues(values: List<String>): String = values.joinToString("") { "${it.length}:$it" }

        /** The values [encodeValues] wrote, or null for anything else. */
        fun decodeValues(encoded: String): List<String>? {
            val values = mutableListOf<String>()
            var i = 0
            while (i < encoded.length) {
                val colon = encoded.indexOf(':', i)
                val length = if (colon < 0) null else encoded.substring(i, colon).toIntOrNull()
                if (length == null || length < 0 || colon + 1 + length > encoded.length) return null
                values += encoded.substring(colon + 1, colon + 1 + length)
                i = colon + 1 + length
            }
            return values
        }
    }
}

/**
 * The local-server form of the Add an MCP server sheet: command, arguments and variable names in saved state, the
 * variables' values in memory only (#595), so a rotation keeps them and the saved-state Bundle never holds them.
 */
@Composable
internal fun rememberLocalMcpForm(): LocalMcpForm {
    val values = rememberTypedSecret("custom-mcp-env-values")
    return rememberSaveable(saver = LocalMcpForm.saver(values)) { LocalMcpForm() }
}

/** A local server can be added before Linux is there, but not started: says so, with the page that installs it. */
@Composable
internal fun LinuxMissing(onOpenLinux: () -> Unit) = Notice(
    stringResource(R.string.library_localmcp_linux_missing_body, stringResource(dev.locus.core.linux.R.string.linux_install_path)),
    Tone.Neutral,
    title = stringResource(R.string.library_localmcp_linux_missing_title),
) { MainButton(stringResource(dev.locus.core.linux.R.string.linux_open), onOpenLinux, Modifier.fillMaxWidth().padding(top = Spacing.sm)) }

@Composable
internal fun ColumnScope.LocalMcpFields(form: LocalMcpForm, linuxInstalled: Boolean, onOpenLinux: () -> Unit, onExample: (LocalMcpExample) -> Unit) {
    if (!linuxInstalled) LinuxMissing(onOpenLinux)
    OutlinedTextField(
        form.command, { form.command = it.replace("\n", " ") },
        label = { Text(stringResource(R.string.library_localmcp_command_label)) },
        supportingText = { Text(stringResource(R.string.library_localmcp_command_hint)) },
        textStyle = LocusType.code,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        form.args, { form.args = it },
        label = { Text(stringResource(R.string.library_localmcp_args_label)) },
        supportingText = { Text(stringResource(R.string.library_localmcp_args_hint)) },
        textStyle = LocusType.code,
        minLines = 1,
        modifier = Modifier.fillMaxWidth(),
    )
    Text(stringResource(R.string.library_localmcp_env_title), style = LocusType.cardTitle)
    SupportingText(stringResource(R.string.library_localmcp_env_hint))
    form.env.forEachIndexed { i, (key, value) ->
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(key, { form.env[i] = it.trim() to value }, label = { Text(stringResource(R.string.library_localmcp_env_name)) }, singleLine = true, textStyle = LocusType.code, modifier = Modifier.weight(1f))
            PasswordField(value, { form.env[i] = key to it }, label = stringResource(R.string.library_localmcp_env_value), compact = true, modifier = Modifier.weight(1f))
            IconButton(onClick = { form.env.removeAt(i) }) {
                Icon(LocusIcons.Trash, contentDescription = stringResource(R.string.library_localmcp_env_remove, key.ifBlank { stringResource(R.string.library_localmcp_env_variable) }))
            }
        }
    }
    TextButton(onClick = { form.env.add("" to "") }) { Text(stringResource(R.string.library_localmcp_env_add)) }

    Text(stringResource(R.string.library_localmcp_examples_title), style = LocusType.cardTitle)
    SupportingText(stringResource(R.string.library_localmcp_examples_hint))
    LOCAL_MCP_EXAMPLES.forEach { ex ->
        // At least a touch target tall: a two-line example at the reading size is 39dp.
        Column(
            Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget).clickable { onExample(ex) }.padding(vertical = Spacing.xs),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(ex.command, style = LocusType.code)
            SupportingText(stringResource(R.string.library_localmcp_example_needs, ex.nameIn(LocalResources.current), ex.needsIn(LocalResources.current)))
        }
    }
}

/** A local MCP server's details: how it is, what it runs, its keys, then Start, Stop, Try again and Remove. */
@Composable
internal fun ColumnScope.LocalServerDetails(entry: ConnectorEntry, onAddSecret: (String) -> Unit, onStart: () -> Unit, onStop: () -> Unit, onRemove: () -> Unit, onAddAgain: () -> Unit = {}) {
    val c = entry.connector
    val local = c.local ?: return
    val health = entry.health
    if (!entry.draft) HealthNote(health, onRetry = onStart.takeIf { entry.hasSecret })
    SupportingText(stringResource(if (entry.draft) R.string.library_localmcp_command_draft else R.string.library_localmcp_command_active))
    CodeSurface(Modifier.fillMaxWidth()) {
        Text((listOf(local.command) + local.args.map { "'$it'" }).joinToString(" "), Modifier.padding(Spacing.md), style = LocusType.code)
    }
    // A backup without keys left part of it out (docs/design/backup.md): said the way a missing key is.
    if (LeftOutOfBackup.inCommand(local)) Notice(stringResource(if (entry.draft) R.string.library_localmcp_backup_missing_draft else R.string.library_localmcp_backup_missing), Tone.Caution) {
        MainButton(stringResource(R.string.library_connectors_add_mcp), onAddAgain, Modifier.fillMaxWidth().padding(top = Spacing.sm))
    }
    if (local.env.isNotEmpty()) JoinedList { local.env.forEach { e -> piece { VariableRow(e, missing = e.secret in entry.missingSecrets, entry.draft, onAddSecret) } } }
    if (entry.draft) return
    // Stopping while it starts cancels the start (or stops it as soon as a chat's start finishes).
    val stoppable = health is LocalMcpHealth.Running || health == LocalMcpHealth.Starting
    SheetActions(onRemove) {
        if (health is LocalMcpHealth.Failed) McpFixButton(c, local, health)
        else TextButton(onClick = if (stoppable) onStop else onStart, enabled = stoppable || entry.hasSecret) { Text(stringResource(if (stoppable) R.string.library_localmcp_stop else R.string.library_localmcp_start)) }
    }
}

/** A variable the server reads, and whether its key is saved. For review, a [draft] also says which key that is. */
@Composable
private fun VariableRow(variable: Connector.EnvVar, missing: Boolean, draft: Boolean, onAddSecret: (String) -> Unit) = Row(
    Modifier.fillMaxWidth().padding(start = Spacing.lg, end = Spacing.sm, top = Spacing.sm, bottom = Spacing.sm), verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        Text(variable.name, style = LocusType.code)
        if (missing) Text(stringResource(R.string.library_localmcp_key_missing), style = LocusType.supporting, color = Locus.colors.onCautionContainer)
        else SupportingText(if (draft) stringResource(R.string.library_localmcp_key_saved_draft, variable.secret) else stringResource(R.string.library_localmcp_key_saved))
    }
    TextButton(onClick = { onAddSecret(variable.secret) }) { Text(stringResource(if (missing) R.string.library_action_add else R.string.library_action_replace)) }
}

/**
 * What "Fix with …" says about a local server that didn't start (docs/design/fix-with-agent.md): its command with its
 * arguments (never its environment's values), the exit code when the reason has one, and the end of its stderr.
 */
internal fun mcpFixRequest(name: String, what: String, local: Connector.Local, failed: LocalMcpHealth.Failed) = FixRequest(
    kind = FixRequest.Kind.MCP_SERVER,
    what = "$name: $what",
    command = LocalLaunch.commandLine(local),
    exitCode = EXIT_CODE.find(failed.reason)?.groupValues?.get(1)?.toIntOrNull(),
    log = failed.stderrTail,
)

private val EXIT_CODE = Regex("""code (-?\d+)""")

/** A server that didn't start: "Fix with …" beside Try again (docs/design/fix-with-agent.md). */
@Composable
private fun McpFixButton(c: Connector, local: Connector.Local, health: LocalMcpHealth.Failed) {
    val name = c.displayName(LocalResources.current)
    val what = stringResource(R.string.library_localmcp_health_failed, health.reason)
    FixWithAgentButton(FixRequest.Kind.MCP_SERVER, { mcpFixRequest(name, what, local, health) })
}

/** How the server is; for one that didn't start, why and the end of what it printed. */
@Composable
private fun HealthNote(health: LocalMcpHealth?, onRetry: (() -> Unit)?) {
    when (health) {
        is LocalMcpHealth.Running -> SupportingText(stringResource(R.string.library_localmcp_health_running))
        LocalMcpHealth.Starting -> SupportingText(stringResource(R.string.library_localmcp_health_starting))
        is LocalMcpHealth.Failed -> Notice(health.reason.replaceFirstChar { it.uppercase() }, Tone.Critical, title = stringResource(R.string.library_localmcp_failed_label)) {
            if (health.stderrTail.isNotBlank()) {
                SupportingText(stringResource(R.string.library_localmcp_health_stderr), modifier = Modifier.padding(top = Spacing.sm))
                Text(health.stderrTail.takeLast(STDERR_SHOWN), style = LocusType.code)
            }
            if (onRetry != null) MainButton(stringResource(R.string.library_action_try_again), onRetry, Modifier.fillMaxWidth().padding(top = Spacing.sm))
        }
        is LocalMcpHealth.Stopped, null -> {
            val reason = (health as? LocalMcpHealth.Stopped)?.reason
            SupportingText(if (reason != null) stringResource(R.string.library_localmcp_health_stopped_reason, reason) else stringResource(R.string.library_localmcp_health_stopped))
        }
    }
}

/** Of the server's last output, enough for its error; "Fix with …" gets all Locus kept. */
private const val STDERR_SHOWN = 1_200
