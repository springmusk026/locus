package dev.locus.core.agent.integrations

/**
 * The flags of England, Scotland and Wales, for [OutboundNormal]: a black flag, a region in tag characters, and the tag
 * that ends it. Tag characters show nothing anywhere else and can hide text, so no others are sent.
 */
internal object OutboundFlags {
    private const val BLACK_FLAG = 0x1F3F4
    private const val TAG = 0xE0000
    private const val LAST_TAG = 0xE007F
    private val FLAGS = listOf("gbeng", "gbsct", "gbwls").map { region -> listOf(BLACK_FLAG) + region.map { TAG + it.code } + LAST_TAG }

    /** How many code points the flag that starts at [i] in [cps] has; 0 when none starts there. */
    fun lengthAt(cps: IntArray, i: Int): Int =
        if (cps[i] != BLACK_FLAG) 0 else FLAGS.firstOrNull { flag -> flag.indices.all { cps.getOrNull(i + it) == flag[it] } }?.size ?: 0
}
