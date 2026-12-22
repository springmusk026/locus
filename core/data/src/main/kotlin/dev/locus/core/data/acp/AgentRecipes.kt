package dev.locus.core.data.acp

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.locus.core.data.linux.LinuxAgentRecipes
import dev.locus.core.data.mcp.LocalLaunch
import dev.locus.core.linux.LinuxEnvironment
import javax.inject.Inject

/**
 * The agents in [AgentCatalog] that run on the phone, for a Linux update to put back
 * (docs/design/linux-setup.md, "Updates keep your home"): it finds them the way the Agents list does
 * (`command -v` on each program) and installs them again with the same recipe the Install button runs.
 * A withdrawn agent ([ExternalAgentSpec.phoneWithdrawn]) has no install: its [ExternalAgentSpec.phoneRestore]
 * links the copy the home kept again, and never deletes or downloads anything.
 */
class CatalogAgentRecipes @Inject constructor(private val linux: LinuxEnvironment) : LinuxAgentRecipes {
    private val installable: List<ExternalAgentSpec> get() = AgentCatalog.builtIn.filter { recipe(it) != null }

    /** What puts [spec] back: its install, or for a withdrawn agent its relink. */
    private fun recipe(spec: ExternalAgentSpec): String? = spec.installScript() ?: spec.phoneRestore

    override suspend fun installed(): List<String> {
        val specs = if (linux.isInstalled) installable.filter { SAFE_NAME.matches(it.binary) && SAFE_NAME.matches(it.id) } else emptyList()
        if (specs.isEmpty()) return emptyList()
        val script = specs.joinToString("; ") { "command -v ${LocalLaunch.shellQuote(it.binary)} >/dev/null 2>&1 && echo ${LocalLaunch.shellQuote(MARK + it.id)}" } + "; true"
        val found = linux.run(script, timeoutMs = CHECK_TIMEOUT_MS, maxChars = CHECK_CHARS).output.lines().map { it.trim() }
            .filter { it.startsWith(MARK) }.map { it.removePrefix(MARK) }.toSet()
        return specs.map { it.id }.filter { it in found }
    }

    override fun name(id: String): String? = AgentCatalog.builtIn.firstOrNull { it.id == id }?.name

    override fun script(id: String): String? = installable.firstOrNull { it.id == id }?.let { recipe(it) }

    private companion object {
        const val MARK = "ok:"
        const val CHECK_TIMEOUT_MS = 30_000L
        const val CHECK_CHARS = 4_000
        val SAFE_NAME = Regex("[A-Za-z0-9._+-]+")
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class AgentRecipesModule {
    @Binds abstract fun recipes(impl: CatalogAgentRecipes): LinuxAgentRecipes
}
