package dev.locus.core.ondevice.gguf

import dev.locus.core.llm.LlmException
import dev.locus.core.model.DeviceState
import dev.locus.core.model.PowerPolicy

/**
 * The stop at critical heat for a llama.cpp reply ([PowerPolicy.stopLocalGeneration]), pure so it's unit-tested
 * on the JVM. Native `generate()` clears its cancel flag as it starts, so a stop that lands just before it is
 * lost: a reply isn't started at critical heat, and the sink cancels again on its next token once the heat flag
 * is up. A heat change after the native call returned doesn't count: that reply finished on its own.
 */
internal object GgufHeat {
    /** Why a reply isn't started now, or null to go ahead. */
    fun refusal(state: DeviceState): LlmException? = if (!PowerPolicy.stopLocalGeneration(state)) null else LlmException(
        "The phone is too hot to run the on-device model right now, so Locus didn't start it. Send again once the phone has cooled.",
    )

    /** Whether the reply was stopped for heat: the flag is up and the native loop ended on the cancel, not on its own. */
    fun stoppedHot(heatFlagged: Boolean, nativeStop: String): Boolean = heatFlagged && nativeStop == CANCELLED

    const val CANCELLED = "cancelled"
}
