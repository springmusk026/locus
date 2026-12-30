package dev.locus.widget

import android.content.res.Resources
import dev.locus.R
import dev.locus.core.data.widget.NeedsYouKind
import dev.locus.core.data.widget.NeedsYouWidgetItem
import dev.locus.core.data.widget.NeedsYouWidgetModel
import dev.locus.core.designsystem.chatTitleText

/**
 * The Needs you widget's words in the app's language, from core/data's model (docs/design/needs-you.md,
 * "The widget"): the header, the line under it, and each row's title and state.
 */
internal object NeedsYouWords {
    /** "3 things need you"; "2 new results" when nothing else does; "Nothing needs you"; "Needs you" while loading or after a failed read. */
    fun header(res: Resources, model: NeedsYouWidgetModel): String = when (model) {
        is NeedsYouWidgetModel.Shown -> when {
            model.asks > 0 -> res.getQuantityString(R.plurals.widget_needs_you_count, model.asks, model.asks)
            model.results > 0 -> res.getQuantityString(R.plurals.widget_needs_you_results, model.results, model.results)
            else -> res.getString(R.string.widget_needs_you_nothing)
        }
        NeedsYouWidgetModel.Loading, NeedsYouWidgetModel.Failed -> res.getString(R.string.widget_needs_you_title)
    }

    /** The line under the header when there are no rows to show: loading, a failed read, or Lock Locus on. */
    fun note(res: Resources, model: NeedsYouWidgetModel): String? = when (model) {
        NeedsYouWidgetModel.Loading -> res.getString(R.string.widget_needs_you_loading)
        NeedsYouWidgetModel.Failed -> res.getString(R.string.widget_needs_you_failed)
        is NeedsYouWidgetModel.Shown -> res.getString(R.string.widget_needs_you_hidden).takeIf { model.hidden && model.count > 0 }
    }

    /** A row's first line: "Locked chat", the chat's or task's title (Locus's own titles worded), or null for none. */
    fun title(res: Resources, item: NeedsYouWidgetItem): String? = when {
        item.locked -> res.getString(R.string.widget_needs_you_locked)
        else -> item.title?.let { chatTitleText(it).asString(res) }
    }

    /** A row's state: "Needs your approval", "Asks you a question", "Waiting for you"… */
    fun state(res: Resources, item: NeedsYouWidgetItem): String = res.getString(
        when (item.kind) {
            NeedsYouKind.APPROVAL -> R.string.widget_needs_you_approval
            NeedsYouKind.QUESTION -> R.string.widget_needs_you_question
            NeedsYouKind.BUDGET -> R.string.widget_needs_you_budget
            NeedsYouKind.SIGN_IN -> R.string.widget_needs_you_sign_in
            NeedsYouKind.BROWSER -> R.string.widget_needs_you_browser
            NeedsYouKind.WAITING -> R.string.widget_needs_you_waiting
            NeedsYouKind.PROPOSAL -> R.string.widget_needs_you_proposal
            NeedsYouKind.RESULT -> R.string.widget_needs_you_result
        },
    )
}
