package org.siloserver.silo.android.ui.navigation

import android.net.Uri
import android.os.Bundle
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import org.siloserver.silo.android.ui.screens.player.PlaySource
import org.siloserver.silo.common.player.video.VideoPlayerRouteArgs
import org.siloserver.silo.model.calendar.CalendarItem
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.section.LibraryCollection
import org.siloserver.silo.model.section.SectionCollectionCard
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.repository.SavedServerCheck
import org.siloserver.silo.repository.ServerRecoveryReason

/**
 * All navigation routes for the Silo app.
 *
 * Screens that take parameters use companion objects with a ROUTE constant
 * containing the placeholder (e.g. "item/{contentId}") for use with NavHost,
 * while the data-class constructor builds the resolved route for navigate().
 */
sealed class Route(val route: String) {

    // --- Auth flow (no bottom nav) ---
    data object ServerSetup : Route("server_setup")

    /**
     * Server setup with the address field prefilled, for an app link naming a
     * server this phone hasn't saved. A separate destination so the plain
     * [ServerSetup] route (a start destination) keeps its exact route string.
     */
    data class ServerSetupPrefilled(val url: String) : Route("server_setup_prefilled?url=${Uri.encode(url)}") {
        companion object {
            const val ROUTE = "server_setup_prefilled?url={url}"
        }
    }
    /** Settings › Accounts: every saved server and its accounts (the route kept its old name). */
    data object ServerList : Route("server_list")

    /** One saved account's page under Settings › Accounts. */
    data class AccountDetail(val accountId: String) : Route("server_list/account/${Uri.encode(accountId)}") {
        companion object {
            const val ROUTE = "server_list/account/{accountId}"
        }
    }
    data object Login : Route("login")

    /** A saved server answers but can't be used as saved. */
    data class ServerRecovery(val problem: SavedServerCheck.Recovery) :
        Route("$PREFIX${problem.serverId}/${problem.reason.name}") {
        companion object {
            const val PREFIX = "server_recovery/"
            const val ROUTE = "$PREFIX{server}/{reason}"

            /** The page whose [ROUTE] arguments these are. */
            fun of(arguments: Bundle?) = ServerRecovery(
                SavedServerCheck.Recovery(
                    serverId = arguments?.getString("server").orEmpty(),
                    reason = ServerRecoveryReason.valueOf(arguments?.getString("reason").orEmpty()),
                ),
            )
        }
    }
    data object Setup : Route("setup")
    data object Signup : Route("signup")

    /** "Forgot password?" from sign-in on [serverId], starting from what its username field held. */
    data class ForgotPassword(val login: String, val serverId: String, val serverUrl: String) :
        Route("forgot_password?login=${Uri.encode(login)}&serverId=${Uri.encode(serverId)}&serverUrl=${Uri.encode(serverUrl)}") {
        companion object {
            const val ROUTE = "forgot_password?login={login}&serverId={serverId}&serverUrl={serverUrl}"
        }
    }

    /**
     * Emailed-invitation claim. The deep link carries the server URL and the
     * single-use token, so the app skips its "which server?" step entirely.
     */
    data class InviteClaim(val server: String, val token: String) : Route(
        "invite_claim?server=${Uri.encode(server)}&token=${Uri.encode(token)}",
    ) {
        companion object {
            const val ROUTE = "invite_claim?server={server}&token={token}"
        }
    }

    /** Server-driven first-run feature tour, shown after profile selection. */
    data object OnboardingTour : Route("onboarding_tour")

    data class PairDevice(
        val token: String? = null,
        val code: String? = null,
        /**
         * Origin of the server that issued this pairing request, when the link
         * named one. Carried so the screen can refuse — and explain — rather
         * than looking the code up against whichever server is active.
         */
        val serverOrigin: String? = null,
        /** Deployment identity from a `silo://device?server=` link, matched by verified identity. */
        val serverId: String? = null,
        /** The link's server origin, to add the server from when it isn't saved. */
        val serverUrl: String? = null,
    ) : Route(
        buildString {
            append("pair_device")
            val params = listOfNotNull(
                token?.takeIf { it.isNotBlank() }?.let { "token=${Uri.encode(it)}" },
                code?.takeIf { it.isNotBlank() }?.let { "code=${Uri.encode(it)}" },
                serverOrigin?.takeIf { it.isNotBlank() }
                    ?.let { "serverOrigin=${Uri.encode(it)}" },
                serverId?.takeIf { it.isNotBlank() }?.let { "serverId=${Uri.encode(it)}" },
                serverUrl?.takeIf { it.isNotBlank() }?.let { "serverUrl=${Uri.encode(it)}" },
            )
            if (params.isNotEmpty()) {
                append("?")
                append(params.joinToString("&"))
            }
        },
    ) {
        companion object {
            const val ROUTE =
                "pair_device?token={token}&code={code}&serverOrigin={serverOrigin}&serverId={serverId}&serverUrl={serverUrl}"
        }
    }

    // --- Profile selection (no bottom nav) ---
    data object ProfileSelection : Route("profiles")
    /** "Choose a new password": the account signed in with a temporary password an admin set. */
    data object PasswordChange : Route("account/password_change")

    /**
     * Change Account: every saved server's accounts, to open another one.
     * [addAccountOn] scrolls to that server's "Add an account" row (Add ›
     * Add an account on the picker).
     */
    data class ChangeAccount(val addAccountOn: String? = null) : Route(
        if (addAccountOn == null) "change_account" else "change_account?addOn=${Uri.encode(addAccountOn)}",
    ) {
        companion object {
            const val ROUTE = "change_account?addOn={addOn}"
        }
    }
    data object CreateProfile : Route("profiles/create")
    data class EditProfile(val profileId: String) : Route("profiles/${Uri.encode(profileId)}/edit") {
        companion object {
            const val ROUTE = "profiles/{profileId}/edit"
        }
    }

    // --- Main tabs (inside bottom nav scaffold) ---
    data object Downloads : Route("downloads")
    data class Search(
        val mediaType: String? = null,
    ) : Route(
        mediaType
            ?.takeIf { it.isNotBlank() }
            ?.let { "search?mediaType=${Uri.encode(it)}" }
            ?: "search",
    ) {
        companion object {
            const val ROUTE = "search?mediaType={mediaType}"
        }
    }
    data object Settings : Route("settings")

    // Settings sub-pages, pushed from the overview on Phone (Tablet renders them
    // inside its 2-pane split layout). They share the overview's SettingsViewModel.
    data object SettingsGeneral : Route("settings/general")
    data object SettingsInterface : Route("settings/interface")
    data object SettingsPlayback : Route("settings/playback")
    data object SettingsPlaybackAdvanced : Route("settings/playback/advanced")
    data object SettingsSubtitles : Route("settings/subtitles")
    data object SettingsDownloads : Route("settings/downloads")
    data object SettingsAccountServer : Route("settings/account_server")
    data object SettingsExternalSignIn : Route("settings/account_server/external_sign_in")
    data object SettingsSupportAbout : Route("settings/support_about")
    data object SettingsAcknowledgements : Route("settings/support_about/acknowledgements")
    data object SettingsNotifications : Route("settings/notifications")
    data object SettingsProfileSelection : Route("settings/profile_selection")
    data object Diagnostics : Route("settings/diagnostics")
    data class DiagnosticsReport(val reportId: String) :
        Route("settings/diagnostics/report/${Uri.encode(reportId)}") {
        companion object {
            const val ROUTE = "settings/diagnostics/report/{reportId}"
        }
    }

    // Canonical tab routes. Home is the USUAL start destination, but not
    // always: an offline launch with downloads starts on Downloads instead, so
    // the bottom-nav popUpTo anchor is read from the live back stack
    // ([bottomMostTabRoute]) rather than assumed to be Home. Libraries and
    // Recommendations back the other media tabs.
    data object Home : Route("home")
    data object Libraries : Route("libraries")
    data object Recommendations : Route("recommendations")
    data object Inbox : Route("inbox")

    /** Every series this device keeps downloaded, opened from Downloads. */
    data object MonitoredSeries : Route("downloads/monitored")

    // --- Requests ---
    data object Requests : Route("requests")
    data object MyRequests : Route("requests/mine")
    data class RequestDiscoverRow(
        val key: String,
        val title: String,
    ) : Route("requests/discover/${Uri.encode(key)}?title=${Uri.encode(title)}") {
        companion object {
            const val ROUTE = "requests/discover/{key}?title={title}"
        }
    }
    data class RequestDetail(
        val mediaType: String,
        val tmdbId: Int,
    ) : Route("requests/detail/${Uri.encode(mediaType)}/$tmdbId") {
        companion object {
            const val ROUTE = "requests/detail/{mediaType}/{tmdbId}"
        }
    }

    // --- Detail screens (back navigation, no bottom nav) ---
    data class ItemDetail(
        val contentId: String,
        val seasonNumber: Int? = null,
        val episodeContentId: String? = null,
        val libraryId: Int? = null,
    ) : Route(
        "item/${contentId.routeEncode()}" +
            listOfNotNull(
                libraryId?.let { "libraryId=$it" },
                seasonNumber?.let { "seasonNumber=$it" },
                episodeContentId
                    ?.takeIf { it.isNotBlank() }
                    ?.let { "episodeContentId=${it.routeEncode()}" },
            ).let { params -> if (params.isEmpty()) "" else "?" + params.joinToString("&") },
    ) {
        companion object {
            const val ROUTE =
                "item/{contentId}?seasonNumber={seasonNumber}&episodeContentId={episodeContentId}&libraryId={libraryId}"
        }
    }

    /** A movie box set: one TMDB collection's movies in one library. */
    data class BoxSet(val boxSetId: String, val libraryId: String) :
        Route("box_set/${boxSetId.routeEncode()}?libraryId=${libraryId.routeEncode()}") {
        companion object {
            const val ROUTE = "box_set/{boxSetId}?libraryId={libraryId}"
        }
    }

    data class PersonDetail(val personId: Long) : Route("person/$personId") {
        companion object {
            const val ROUTE = "person/{personId}"
        }
    }

    // --- Catalog / Browse ---
    data class Browse(val libraryId: Int? = null) : Route(
        if (libraryId != null) "browse?libraryId=$libraryId" else "browse"
    ) {
        companion object {
            const val ROUTE = "browse?libraryId={libraryId}"
        }
    }

    data class CollectionDetail(
        val collectionId: String,
        val libraryId: Int? = null,
        val source: String? = null,
        val mediaScope: String? = null,
    ) : Route(
        buildString {
            append("collection/${collectionId.routeEncode()}")
            val parameters = buildList {
                libraryId?.let { add("libraryId=$it") }
                source?.takeIf { it.isNotBlank() }?.let { add("source=${it.routeEncode()}") }
                mediaScope?.let { add("mediaScope=${it.routeEncode()}") }
            }
            if (parameters.isNotEmpty()) append("?${parameters.joinToString("&")}")
        },
    ) {
        companion object {
            const val ROUTE = "collection/{collectionId}?libraryId={libraryId}&source={source}&mediaScope={mediaScope}"
        }
    }

    /**
     * A Home row's full page ([libraryId] null) or a library row's, titled
     * with the row's title. [mediaScope] keeps a mixed library's Movies or
     * Series filter. [isCollection] marks a row of one collection's titles.
     */
    data class SectionBrowse(
        val sectionId: String,
        val title: String,
        val libraryId: Int? = null,
        val mediaScope: String? = null,
        val isCollection: Boolean = false,
    ) : Route(
        buildString {
            append("section/${sectionId.routeEncode()}?title=${title.routeEncode()}")
            libraryId?.let { append("&libraryId=$it") }
            mediaScope?.let { append("&mediaScope=${it.routeEncode()}") }
            if (isCollection) append("&collection=true")
        },
    ) {
        companion object {
            const val ROUTE =
                "section/{sectionId}?title={title}&libraryId={libraryId}&mediaScope={mediaScope}&collection={collection}"
        }
    }

    // --- Player / casting (fullscreen or hidden shell routes, no menu entries) ---
    data object SiloCastRemote : Route("silocast/remote")

    data class Player(
        val contentId: String,
        val fileId: Int? = null,
        val quality: String? = null,
        val audioTrackIndex: Int? = null,
        val subtitleTrackIndex: Int? = null,
        val resumePositionSeconds: Double? = null,
        val roomId: String? = null,
        val libraryId: Int? = null,
        /** The running shuffle this item is a pick of; picks play from the beginning. */
        val shuffleId: String? = null,
        /** The viewer picked [fileId] in a version picker: the start pins it. */
        val versionChosen: Boolean = false,
        /** The viewer was asked and chose between the copy saved on this device ([fileId]) and the stream. */
        val source: PlaySource? = null,
    ) : Route(
        buildString {
            append("player/${contentId.routeEncode()}")
            val queryParams = listOfNotNull(
                libraryId?.let { "libraryId=$it" },
                fileId?.let { "fileId=$it" },
                "versionChosen=true".takeIf { versionChosen && fileId != null },
                source?.let { "playSource=${it.wire}" },
                // normalizeQuality is a closed wire-value set, so no URI
                // escaping (or Android framework dependency) is needed here.
                VideoPlayerRouteArgs.normalizeQuality(quality)?.let { "quality=$it" },
                audioTrackIndex?.let { "audioTrackIndex=$it" },
                subtitleTrackIndex?.let { "subtitleTrackIndex=$it" },
                VideoPlayerRouteArgs.encodeResumePosition(resumePositionSeconds)
                    ?.let { "${VideoPlayerRouteArgs.RESUME_POSITION}=$it" },
                roomId?.takeIf { it.isNotBlank() }?.let { "roomId=${Uri.encode(it)}" },
                shuffleId?.takeIf { it.isNotBlank() }?.let { "shuffleId=${Uri.encode(it)}" },
            )
            if (queryParams.isNotEmpty()) {
                append("?")
                append(queryParams.joinToString("&"))
            }
        },
    ) {
        companion object {
            const val ROUTE =
                "player/{contentId}?libraryId={libraryId}&fileId={fileId}&versionChosen={versionChosen}&quality={quality}&audioTrackIndex={audioTrackIndex}&subtitleTrackIndex={subtitleTrackIndex}&resumePosition={resumePosition}&roomId={roomId}&shuffleId={shuffleId}&playSource={playSource}"
        }
    }

    // --- Watch Party (synchronized playback rooms) ---

    /**
     * The Watch Party hub. [invite] and [host] are opaque handoff ids for a
     * pending invitation or item held in memory by `WatchPartyHandoff`; the
     * join token itself never appears in a route.
     */
    data class WatchPartyHub(val invite: String? = null, val host: String? = null) : Route(
        buildString {
            append("watch_party")
            val params = listOfNotNull(
                invite?.takeIf { it.isNotBlank() }?.let { "$ARG_INVITE=${Uri.encode(it)}" },
                host?.takeIf { it.isNotBlank() }?.let { "$ARG_HOST=${Uri.encode(it)}" },
            )
            if (params.isNotEmpty()) {
                append("?")
                append(params.joinToString("&"))
            }
        },
    ) {
        companion object {
            const val ARG_INVITE = "invite"
            const val ARG_HOST = "host"
            const val ROUTE = "watch_party?$ARG_INVITE={$ARG_INVITE}&$ARG_HOST={$ARG_HOST}"
        }
    }

    data class WatchPartyLobby(val roomId: String) : Route("watch_party/lobby/${Uri.encode(roomId)}") {
        companion object {
            const val ROUTE = "watch_party/lobby/{roomId}"
            const val ARG_ROOM_ID = "roomId"
        }
    }

    // --- Audiobook player (fullscreen, audio-only UI) ---
    data class AudiobookPlayer(
        val contentId: String,
        val fileId: Int? = null,
        val fromStart: Boolean = false,
        // Whole-book (global) start offset for Parts / Chapters. The player VM
        // resolves which part contains it; null resumes from the stored position.
        val startPosition: Double? = null,
        val libraryId: Int? = null,
    ) : Route(
        "audiobook/${contentId.routeEncode()}" +
            listOfNotNull(
                libraryId?.let { "libraryId=$it" },
                fileId?.let { "fileId=$it" },
                if (fromStart) "fromStart=true" else null,
                startPosition?.takeIf { it.isFinite() && it >= 0.0 }?.let { "startPosition=$it" },
            ).let { params -> if (params.isEmpty()) "" else "?" + params.joinToString("&") },
    ) {
        companion object {
            const val ROUTE =
                "audiobook/{contentId}?libraryId={libraryId}&fileId={fileId}&fromStart={fromStart}&startPosition={startPosition}"
            const val ARG_CONTENT_ID = "contentId"
            const val ARG_FILE_ID = "fileId"
            const val ARG_FROM_START = "fromStart"
            const val ARG_START_POSITION = "startPosition"
        }
    }

    // --- Book reader (fullscreen, dispatches by BookFormat) ---
    data class BookReader(val contentId: String, val fileId: Int? = null, val libraryId: Int? = null) : Route(
        "reader/${contentId.routeEncode()}" + listOfNotNull(
            fileId?.let { "fileId=$it" },
            libraryId?.let { "libraryId=$it" },
        ).let { params -> if (params.isEmpty()) "" else "?" + params.joinToString("&") },
    ) {
        companion object {
            const val ROUTE = "reader/{contentId}?fileId={fileId}&libraryId={libraryId}"
            const val ARG_CONTENT_ID = "contentId"
            const val ARG_FILE_ID = "fileId"
        }
    }

    // --- Calendar / upcoming ---
    data object Calendar : Route("calendar")

    /** Calendar as a page of its own, opened from the profile menu while Live has its tab. */
    data object CalendarPage : Route("calendar_page")

    // --- Live TV ---
    /** The Live TV guide. Shows "not available" when this profile has no Live TV. */
    data object LiveTv : Route("live_tv")

    /** Watching a channel; with no [channelId], the one this device tuned last. */
    data class LiveTvChannel(val channelId: String? = null) : Route(
        channelId?.takeIf { it.isNotBlank() }?.let { "live_tv/watch?channelId=${it.routeEncode()}" } ?: "live_tv/watch",
    ) {
        companion object {
            const val ROUTE = "live_tv/watch?channelId={channelId}"
        }
    }

    // --- Personal data ---
    data object Favorites : Route("favorites")
    data object Watchlist : Route("watchlist")
    data object History : Route("history")
    data object PersonalLists : Route("personal_lists")
    data object Collections : Route("collections")

}

fun libraryCollectionDetailRoute(
    collection: LibraryCollection,
    libraryId: Int,
    mediaScope: String? = null,
): String = Route.CollectionDetail(
    collectionId = collection.id,
    libraryId = libraryId,
    mediaScope = mediaScope,
    source = if (collection.kind == "user_collections") {
        "user_collection"
    } else {
        "library_collection"
    },
).route

/**
 * Opens a card of a row of collections. A personal collection opens as the
 * Collections screen opens it; a server collection opens in [libraryId] (the
 * card's library unless a library page passes its own) with [mediaScope].
 * Null when a server collection has no library to open in.
 */
fun sectionCollectionCardRoute(
    card: SectionCollectionCard,
    libraryId: Int? = card.libraryIdInt,
    mediaScope: String? = null,
): String? = if (card.isUserCollection) {
    Route.CollectionDetail(card.id).route
} else {
    libraryId?.let {
        Route.CollectionDetail(
            collectionId = card.id,
            libraryId = it,
            source = "library_collection",
            mediaScope = mediaScope,
        ).route
    }
}

/**
 * Continue Watching episodes belong to the unified series detail surface.
 * Preserve the episode as route state so opening (for example) S3E1 loads the
 * parent series, selects Season 3, and focuses that exact episode in its rail.
 */
/**
 * Detail route for a card on a row's full page, matching the row: an episode
 * opens its series at that season and episode, as Home's rows do.
 */
internal fun sectionBrowseDetailRoute(item: BrowseItem, libraryId: Int?): String {
    val seriesId = item.seriesId?.takeIf { it.isNotBlank() }
    return if (item.type.equals("episode", ignoreCase = true) && seriesId != null && item.seasonNumber != null) {
        Route.ItemDetail(
            contentId = seriesId,
            seasonNumber = item.seasonNumber,
            episodeContentId = item.contentId,
            libraryId = libraryId,
        ).route
    } else {
        Route.ItemDetail(item.contentId, libraryId = libraryId).route
    }
}

/** A calendar episode opens its series at that season and episode; anything else opens itself. */
internal fun calendarDetailRoute(item: CalendarItem): String {
    val seriesId = item.seriesId?.takeIf { it.isNotBlank() }
    return if (item.isEpisode && seriesId != null && item.seasonNumber != null) {
        Route.ItemDetail(
            contentId = seriesId,
            seasonNumber = item.seasonNumber,
            episodeContentId = item.contentId,
        ).route
    } else {
        Route.ItemDetail(item.contentId).route
    }
}

internal fun continueWatchingDetailRoute(item: SectionItem, libraryId: Int? = null): String {
    val seriesId = item.seriesId?.takeIf { it.isNotBlank() }
    return if (item.type.equals("episode", ignoreCase = true) && seriesId != null) {
        Route.ItemDetail(
            contentId = seriesId,
            seasonNumber = item.seasonNumber,
            episodeContentId = item.contentId,
            libraryId = libraryId,
        ).route
    } else {
        Route.ItemDetail(item.contentId, libraryId = libraryId).route
    }
}

/**
 * Percent-encode a value for use as a route path segment.
 *
 * Deliberately `java.net.URLEncoder` rather than `android.net.Uri.encode`:
 * routes are built in plain JVM unit tests, where `android.net.Uri` is stubbed
 * and silently returns null — a route would become "item/null" and the test
 * would assert against nonsense. Mirrors the TV app's `routeEncode`.
 *
 * `URLEncoder` is form encoding, where a space becomes `+`; a path segment
 * needs `%20`, hence the fixup.
 */
private fun String.routeEncode(): String =
    URLEncoder.encode(this, StandardCharsets.UTF_8.toString()).replace("+", "%20")
