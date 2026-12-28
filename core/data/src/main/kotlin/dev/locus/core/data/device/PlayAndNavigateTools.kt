package dev.locus.core.data.device

import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.bool
import dev.locus.core.agent.str
import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import dev.locus.core.model.DeviceIntegrations
import dev.locus.core.model.MusicWords
import dev.locus.core.model.TaskDrafts
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonObject

/** What Locus asks the music app for ([PhoneIntents.playMedia]). [words] is all of it in one line; empty for anything. */
data class MediaRequest(val words: String, val title: String? = null, val artist: String? = null, val album: String? = null, val genre: String? = null)

/** A place for the maps app: shown on the map, or with [navigate] as where turn-by-turn directions go ([PhoneIntents.map]). */
data class MapRequest(val place: String, val navigate: Boolean)

/**
 * The reason a helper's call asks: its task was written by the agent, not by the user, so nobody asked for this in plain
 * words. The same rule as for timers ([ClockTool]): a chat's own call runs at once, taint asks, an unattended run proposes.
 */
private suspend fun helperReason(): ApprovalLineText? =
    if ((currentCoroutineContext()[ToolCallContext]?.depth ?: 0) > 0) ApprovalLineText(ApprovalPhrase.REASON_START_HELPER) else null

/** device_play_media (docs/design/phone-integrations.md, "Music and navigation"). */
internal class PlayMediaTool(private val ask: suspend (MediaRequest) -> AppAnswer) : Tool {
    override val risk = ToolRisk.WRITE
    override val defaultPolicy = ToolPolicy.ALLOW
    override val spec = ToolSpec(
        DeviceIntegrations.PLAY_MEDIA,
        "Ask the phone's music app to play music: a song, artist, album or genre. Leave everything out for whatever the app picks. " +
            "Music apps usually start playing without a tap.",
        ObjectSchema()
            .string("title", "Song title.", required = false)
            .string("artist", "Artist or band.", required = false)
            .string("album", "Album.", required = false)
            .string("genre", "Genre.", required = false)
            .string("query", "Only when you can't tell which of the others it is: the words to search for. Not used with any of them.", required = false)
            .build(),
    )

    override fun describe(args: JsonObject) = describeText(args).english

    override fun describeText(args: JsonObject) = request(args).words.let {
        if (it.isEmpty()) ApprovalLineText(ApprovalPhrase.ASK_MUSIC_ANY) else ApprovalLineText(ApprovalPhrase.ASK_MUSIC, it)
    }

    override suspend fun mustConfirmText(args: JsonObject): ApprovalLineText? = helperReason()

    override suspend fun execute(args: JsonObject): ToolResult {
        val request = request(args)
        val what = if (request.words.isEmpty()) "something" else "“${request.words}”"
        return when (ask(request)) {
            AppAnswer.ASKED -> ToolResult(
                "Asked the music app to play $what. Android doesn't say whether it did, so tell the user you asked the music app, " +
                    "never that it is playing. If the phone or the app shows a choice, the user picks there.",
            )
            AppAnswer.NO_APP -> ToolResult.error("No music app on this phone takes play requests from other apps, so nothing was asked.")
            AppAnswer.NOT_ON_SCREEN -> ToolResult.error(
                "Locus is in the background, so Android doesn't let it ask the music app now. Nothing was asked. Ask the user to open Locus and try again.",
            )
        }
    }

    private fun request(args: JsonObject): MediaRequest {
        val words = MusicWords.of(args::str)
        fun field(name: String) = MusicWords.clean(args.str(name))
        return MediaRequest(words, field("title"), field("artist"), field("album"), field("genre"))
    }
}

/**
 * device_directions: the map at a place, which starts nothing, or with `navigate` turn-by-turn directions there, which an
 * app may start at once. Android has no intent for that which belongs to no app: Locus asks with Google Maps' address
 * (other apps may take it too) and, when none does, opens the map instead and says so.
 */
internal class DirectionsTool(private val ask: suspend (MapRequest) -> AppAnswer) : Tool {
    override val risk = ToolRisk.WRITE
    override val defaultPolicy = ToolPolicy.ALLOW
    override val spec = ToolSpec(
        DeviceIntegrations.DIRECTIONS,
        "Open the maps app at a place or address, or ask it to navigate there.",
        ObjectSchema()
            .string("place", "Address or place name.")
            .boolean("navigate", "True to ask for turn-by-turn directions by car from where the user is now. The app may start them without a tap.")
            .build(),
    )

    override fun describe(args: JsonObject) = describeText(args)?.english ?: "Map: ${place(args)}"

    override fun describeText(args: JsonObject): ApprovalLineText? =
        if (navigates(args)) ApprovalLineText(ApprovalPhrase.ASK_NAVIGATION, place(args)) else null

    override suspend fun mustConfirmText(args: JsonObject): ApprovalLineText? = if (navigates(args)) helperReason() else null

    override suspend fun precheck(args: JsonObject): String? = "place is missing: give an address or a place name.".takeIf { place(args).isEmpty() }

    override suspend fun execute(args: JsonObject): ToolResult {
        precheck(args)?.let { throw ToolException(it) }
        val place = place(args)
        val asked = if (navigates(args)) ask(MapRequest(place, navigate = true)) else null
        return when (asked) {
            AppAnswer.ASKED -> ToolResult(
                "Asked the maps app for turn-by-turn directions to “$place”. Android doesn't say whether they started, so tell the user you " +
                    "asked for them, never that navigation is running. If the phone or the app shows a choice, the user picks there.",
            )
            AppAnswer.NOT_ON_SCREEN -> OFF_SCREEN
            AppAnswer.NO_APP, null -> openMap(place, instead = asked != null)
        }
    }

    private suspend fun openMap(place: String, instead: Boolean): ToolResult = when (ask(MapRequest(place, navigate = false))) {
        AppAnswer.ASKED -> ToolResult(
            if (instead) {
                "No app on this phone takes requests for turn-by-turn directions, so Locus opened the map at “$place” instead. Nothing is " +
                    "navigating: tell the user that, and that they can start the directions there."
            } else {
                "Opened the map at “$place”. No directions were started."
            },
        )
        AppAnswer.NO_APP -> ToolResult.error("No maps app on this phone can show a place, so nothing was opened.")
        AppAnswer.NOT_ON_SCREEN -> OFF_SCREEN
    }

    /** The place on one line, the same for the card, the app and the answer: a second line on the card would read as Locus's own words. */
    private fun place(args: JsonObject) = TaskDrafts.oneLine(args.str("place").orEmpty())

    private fun navigates(args: JsonObject) = args.bool("navigate") == true

    private companion object {
        val OFF_SCREEN = ToolResult.error(
            "Locus is in the background, so Android doesn't let it open the maps app now. Nothing was opened. Ask the user to open Locus and try again.",
        )
    }
}
