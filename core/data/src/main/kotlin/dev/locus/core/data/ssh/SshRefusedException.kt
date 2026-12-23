package dev.locus.core.data.ssh

import dev.locus.core.agent.ToolException

/**
 * [SshService.withClient] refused to connect where trying again can't help: the machine isn't known, its host key
 * isn't confirmed or isn't the one confirmed, no credentials are saved or it wants some, it rejected the login, or it
 * has no algorithm in common with Locus. A machine that can't be reached, or a connection that broke, stays a plain
 * [ToolException]: those are worth another try (docs/design/external-agents.md, "When the SSH connection drops").
 */
class SshRefusedException(message: String) : ToolException(message)
