package dev.locus

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SceneStrategyScope
import dev.locus.core.designsystem.ListDetailPanes
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.windowTwoPane
import dev.locus.feature.chat.NoChatOpen

/*
 * How MainActivity's back stack is laid out on screen (docs/design/adaptive-layout.md): home's list and the chat
 * open from it side by side on a tablet-sized window, every other screen alone and at most Sizes.contentMax wide.
 */

/** What an entry is in the list-detail layout, kept in its metadata ([ListDetail.list], [ListDetail.detail]). */
internal enum class PaneRole { List, Detail }

internal object ListDetail {
    private const val ROLE = "dev.locus.pane"

    /** Home: the list. */
    val list: Map<String, Any> = mapOf(ROLE to PaneRole.List)

    /** A chat: what opens from the list. */
    val detail: Map<String, Any> = mapOf(ROLE to PaneRole.Detail)

    fun roleOf(entry: NavEntry<*>): PaneRole? = entry.metadata[ROLE] as? PaneRole

    /**
     * How many entries at the end of a back stack whose entries have [roles] the two-pane layout shows: 2 for
     * the list with a chat open from it, 1 for the list alone (an empty chat pane), null for one screen alone.
     * A chat opened from anything but the list (a task, a notification over another chat) is a screen of its own.
     */
    fun shown(roles: List<PaneRole?>): Int? = when {
        roles.lastOrNull() == PaneRole.List -> 1
        roles.size >= 2 && roles.last() == PaneRole.Detail && roles[roles.lastIndex - 1] == PaneRole.List -> 2
        else -> null
    }

    /**
     * The chat open beside home in [backStack], for home to mark its row: the top chat while it sits right above
     * home and the two panes show ([twoPane]); null otherwise, and always one screen at a time.
     */
    fun openChatId(backStack: List<NavKey>, twoPane: Boolean): String? {
        val chat = backStack.lastOrNull() as? ChatRoute
        return chat?.conversationId?.takeIf { twoPane && backStack.getOrNull(backStack.lastIndex - 1) == ConversationsRoute }
    }
}

/**
 * The list and its chat in one scene while the window is wide and tall enough ([twoPane], [windowTwoPane]). The
 * scene's previous entries are those under the list, so back (and its predictive preview) leaves the pair for the
 * screen before it; NavDisplay pops once per entry the scene shows. At the bottom of the stack there is nothing to
 * preview and back leaves the app, as from home.
 */
internal class ListDetailSceneStrategy<T : Any>(private val twoPane: Boolean, private val keys: PaneKeys = PaneKeys()) : SceneStrategy<T> {
    override fun SceneStrategyScope<T>.calculateScene(entries: List<NavEntry<T>>): Scene<T>? =
        ListDetail.shown(entries.map(ListDetail::roleOf))?.takeIf { twoPane }?.let { shown ->
            val panes = entries.takeLast(shown)
            ListDetailScene(list = panes.first(), detail = panes.getOrNull(1), previousEntries = entries.dropLast(shown), keys = keys)
        }
}

/**
 * MainActivity's scenes for the window now: the two panes where [windowTwoPane], else one screen at a time.
 * [twoPane] reads the window when it's called, so a pick on home made after a resize goes where the layout is;
 * [keys] are the panes' keyboard shortcuts.
 */
internal class AppScenes(val strategies: List<SceneStrategy<NavKey>>, val twoPane: () -> Boolean, val keys: PaneKeys)

@Composable
internal fun rememberAppScenes(keys: PaneKeys): AppScenes {
    val twoPane = windowTwoPane()
    val now by rememberUpdatedState(twoPane)
    return remember(twoPane, keys) { AppScenes(listOf(ListDetailSceneStrategy(twoPane, keys), CappedSceneStrategy()), twoPane = { now }, keys = keys) }
}

/**
 * The same screen on top in [from] and [to]: only the layout changed (a rotation, an unfold or a resize across the
 * two-pane size, or the chat beside home closed), not where the user is, so no page moves in.
 */
internal fun sameScreen(from: Scene<*>, to: Scene<*>): Boolean = from.entries.lastOrNull()?.contentKey == to.entries.lastOrNull()?.contentKey

/** [motion], unless only the layout changed ([sameScreen]): then the new layout shows at once. */
internal fun pageMotionUnlessRelayout(from: Scene<*>, to: Scene<*>, motion: () -> ContentTransform): ContentTransform =
    if (sameScreen(from, to)) EnterTransition.None togetherWith ExitTransition.None else motion()

/** Home's list with [detail] (or the empty chat pane) beside it. One key for every chat, so picking another doesn't move the list. */
internal data class ListDetailScene<T : Any>(
    private val list: NavEntry<T>,
    private val detail: NavEntry<T>?,
    override val previousEntries: List<NavEntry<T>>,
    private val keys: PaneKeys = PaneKeys(),
) : Scene<T> {
    override val key: Any = ListDetailScene::class to list.contentKey
    override val entries: List<NavEntry<T>> = listOfNotNull(list, detail)
    override val content: @Composable () -> Unit = {
        // While on screen, Esc and Ctrl+K belong to both panes (PaneKeys).
        DisposableEffect(keys) {
            keys.shown++
            onDispose { keys.shown-- }
        }
        ListDetailPanes(list = { list.Content() }, detail = { detail?.Content() ?: NoChatOpen() }, modifier = with(keys) { Modifier.searchKeys() })
    }
}

/** Any other screen: alone, at most [Sizes.contentMax] wide and centred, as every screen was before panes. */
internal class CappedSceneStrategy<T : Any> : SceneStrategy<T> {
    override fun SceneStrategyScope<T>.calculateScene(entries: List<NavEntry<T>>): Scene<T> =
        CappedScene(entries.last(), entries.dropLast(1))
}

internal data class CappedScene<T : Any>(
    private val entry: NavEntry<T>,
    override val previousEntries: List<NavEntry<T>>,
) : Scene<T> {
    override val key: Any = entry.contentKey
    override val entries: List<NavEntry<T>> = listOf(entry)
    override val content: @Composable () -> Unit = {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Box(Modifier.widthIn(max = Sizes.contentMax)) { entry.Content() }
        }
    }
}
