package dev.locus.core.data.mcp

import dev.locus.core.agent.home.AgentHome

/** Connectors for tests that only list the tools: made without running the constructor, but for the skills the tools are given. */
internal fun blankMcpClients(home: AgentHome): McpClients {
    val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    val clients = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, McpClients::class.java) as McpClients
    McpClients::class.java.getDeclaredField("skills").apply { isAccessible = true }.set(clients, McpSkills(clients, home))
    return clients
}
