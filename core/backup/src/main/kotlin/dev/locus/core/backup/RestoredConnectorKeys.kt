package dev.locus.core.backup

import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.Connector
import dev.locus.core.agent.home.ConnectorKeys
import dev.locus.core.data.restore.LeftOutOfBackup
import dev.locus.core.datastore.SecretStore
import java.util.UUID

/**
 * Which key each restored connector names, on a phone that keeps its own (docs/design/backup.md, "Keys and logins stay with
 * their address"). A local server this phone has, with the same command and arguments, uses the key names it uses here.
 * Any other names keys of its own, so the user enters them. An online connector's key has its address saved with it
 * ([dev.locus.core.data.mcp.ConnectorKeyOrigins]); only while the vault can't be read is its name compared too.
 * [named]: the connectors in the stage as they are now, whose key names are taken.
 */
internal class RestoredConnectorKeys(private val phone: ThisPhone, private val named: () -> List<Connector>) {
    private val given = mutableSetOf<String>()

    /**
     * This phone's own connector that [c], a local server with the key names of [rebind], is: the same command, arguments
     * and variables. Null when it is another one, or when the backup brings the variables' values.
     */
    fun here(c: Connector): Connector? =
        phone.connectors.firstOrNull { c.isLocalMcp && it.id == c.id && it.local == c.local }?.takeIf { phone.keepsKeys || it.secretNames.isEmpty() }

    /** Whether [c], with the key names of [rebind], gives a key saved on this phone to the command it runs. */
    fun usesSavedKey(c: Connector): Boolean = c.isLocalMcp && c.secretNames.any { phone.mayHave(SecretStore.connectorSecret(it)) }

    /** [c] with the key names it has on this phone. */
    fun rebind(c: Connector): Connector {
        val mine = phone.connectors.firstOrNull { it.id == c.id }
        val local = c.local
        return when {
            !phone.keepsKeys -> c
            local != null -> c.copy(local = rebind(c.id, local, mine?.local?.takeIf { sameCommand(it, local) }))
            phone.saved != null || c.auth.type !in ConnectorKeys.KEY_TYPES || sameKey(mine, c) -> c
            else -> c.copy(auth = c.auth.copy(secret = freeName(c.id, "token")))
        }
    }

    /** [local] of the connector [id]; [mine] is this phone's server of the same command, which is whole. */
    private fun rebind(id: String, local: Connector.Local, mine: Connector.Local?): Connector.Local {
        val env = local.env.map { e ->
            val known = mine?.env?.firstOrNull { it.name == e.name }
            when {
                known != null -> known
                isFree(id, e.secret) -> e
                else -> e.copy(secret = freeName(id, AgentHome.slug(e.name)))
            }
        }
        return local.copy(command = mine?.command ?: local.command, args = mine?.args ?: local.args, env = env)
    }

    /** Whether [local] is [mine]'s command, or what a backup without keys keeps of it. */
    private fun sameCommand(mine: Connector.Local, local: Connector.Local): Boolean {
        val same = mine.command == local.command && mine.args == local.args
        return same || (LeftOutOfBackup.inCommand(local) && CommandLineSecrets.local(mine.command, mine.args) == Pair(local.command, local.args))
    }

    private fun sameKey(mine: Connector?, c: Connector): Boolean =
        mine != null && mine.auth.secret == c.auth.secret && ConnectorKeys.origin(mine.baseUrl) == ConnectorKeys.origin(c.baseUrl)

    /** No key here goes by [secret], and no other connector of the backup names it. */
    private fun isFree(id: String, secret: String): Boolean =
        !phone.mayHave(SecretStore.connectorSecret(secret)) && named().none { it.id != id && secret in it.secretNames }

    /** A key name for [id]'s [part] that nothing has. While the vault can't be read, one that can't be in it. */
    private fun freeName(id: String, part: String): String {
        val first = if (phone.saved == null) "$id-$part-${UUID.randomUUID()}" else "$id-$part"
        val taken = given + named().flatMap { it.secretNames }
        return generateSequence(1) { it + 1 }.map { if (it == 1) first else "$first-$it" }
            .first { it !in taken && (phone.saved == null || !phone.mayHave(SecretStore.connectorSecret(it))) }
            .also(given::add)
    }
}
