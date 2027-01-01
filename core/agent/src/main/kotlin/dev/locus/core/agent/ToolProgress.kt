package dev.locus.core.agent

/**
 * How far a running call is, as the service doing the work reports it, for the chat's live line only: it never goes into
 * the transcript or to the model. [from] is the service's name as the user knows it, [percent] is null when it doesn't
 * say how much there is in all, and [message] is the service's own words, on one line.
 */
data class ToolProgress(val from: String, val percent: Int?, val message: String?)
