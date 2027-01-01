package dev.locus.core.model

/** Whether the disk was full, as Android's file calls say it. */
fun Throwable.isNoSpace(): Boolean =
    generateSequence(this) { it.cause }.mapNotNull { it.message }.any { "No space left" in it || "ENOSPC" in it }
