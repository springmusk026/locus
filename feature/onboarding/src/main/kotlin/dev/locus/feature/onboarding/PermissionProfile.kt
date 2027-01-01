package dev.locus.feature.onboarding

import androidx.annotation.StringRes
import dev.locus.core.agent.Tool
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolReach
import dev.locus.core.model.ToolRisk

/** A starting point for the approval policies; every tool can still be changed in Settings. */
enum class PermissionProfile(@StringRes val titleRes: Int, @StringRes val summaryRes: Int, @StringRes val shortRes: Int) {
    Careful(R.string.onboarding_profile_careful_title, R.string.onboarding_profile_careful_summary, R.string.onboarding_profile_careful_short),
    Balanced(R.string.onboarding_profile_balanced_title, R.string.onboarding_profile_balanced_summary, R.string.onboarding_profile_balanced_short),
    Autonomous(R.string.onboarding_profile_autonomous_title, R.string.onboarding_profile_autonomous_summary, R.string.onboarding_profile_autonomous_short);

    /**
     * The per-tool overrides this profile needs. Only differences from each tool's own default are
     * stored, so tools added later (and changed defaults) still apply. A tool that is denied by
     * default stays denied. What each profile promises (docs/design/permission-profiles.md):
     * - Careful: only reads that stay on the phone ([ToolReach.PHONE]) run on their own; everything that
     *   writes, runs, or reaches a server or a machine asks, reads included.
     * - Autonomous: everything else runs on its own, except tools that reach the user's own machines over
     *   SSH ([ToolReach.MACHINE]), which keep their defaults. A project's commands that run on a machine
     *   follow those too ([dev.locus.core.model.RemoteRouting]). It also turns [auto] on.
     */
    fun overrides(tools: List<Tool>): Map<String, ToolPolicy> = tools.mapNotNull { tool ->
        val default = tool.defaultPolicy
        val wanted = when {
            default == ToolPolicy.DENY -> default
            this == Careful -> if (tool.risk == ToolRisk.READ && tool.reach == ToolReach.PHONE) default else ToolPolicy.ASK
            this == Autonomous -> if (tool.reach == ToolReach.MACHINE) default else ToolPolicy.ALLOW
            else -> default
        }
        (tool.spec.name to wanted).takeIf { wanted != default }
    }.toMap()

    /** Whether Auto is on with it (docs/design/auto-mode.md): what would still ask is checked by a second model instead. */
    val auto: Boolean get() = this == Autonomous
}
