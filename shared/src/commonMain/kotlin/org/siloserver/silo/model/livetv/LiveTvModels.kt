package org.siloserver.silo.model.livetv

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Wire models of `/api/v2/tv` (the server's `docs/tv-api.md`). A scheduled
 * channel is a timeline the server lays out from library files: a tune names
 * the file on air, and the library player plays it. A live channel comes from
 * a source outside the library and plays through a live session.
 * [TvChannel.mode] tells the two apart. Every answer is the acting profile's
 * own projection.
 */

/** `GET /api/v2/tv/capabilities`. */
@Serializable
data class TvCapabilities(
    val state: String = "",
    val allowed: Boolean = false,
    @SerialName("supported_modes") val supportedModes: List<String> = emptyList(),
    @SerialName("home_rows") val homeRows: Boolean = false,
    @SerialName("live_hevc") val liveHevc: Boolean = false,
    /** A channel may start on the first part of its first segment, and a read may wait for a change. */
    @SerialName("live_quick_start") val liveQuickStart: Boolean = false,
    /** A live heartbeat may carry how often and how long the picture stalled. */
    @SerialName("live_stall_reports") val liveStallReports: Boolean = false,
    /** The extra seconds of buffer the administrator chose for everyone, where viewers can choose their own. */
    @SerialName("live_buffer_default_seconds") val liveBufferDefaultSeconds: Int? = null,
    /** A program read by itself says the same of a scheduled program as of a live one, and takes artwork sizes. */
    @SerialName("program_details") val programDetails: Boolean = false,
) {
    /** TV channels are on and the acting profile may use them. */
    val isAvailable: Boolean get() = state == STATE_AVAILABLE && allowed

    /** [liveBufferDefaultSeconds] where the profile can watch channels it applies to: live ones, not scheduled ones. */
    val offeredLiveBuffer: Int? get() = liveBufferDefaultSeconds.takeIf { isAvailable && MODE_LIVE in supportedModes }

    companion object {
        const val STATE_AVAILABLE = "available"
        const val MODE_LIVE = "live"
    }
}

@Serializable
data class TvChannel(
    val id: String,
    val name: String,
    /** A display string two channels can share; absent when the channel has none. */
    val number: String? = null,
    /** `live` for a live channel. */
    val mode: String = "",
    /** One of a fixed list of names the client draws from its own theme; an unknown one reads as none. */
    val color: String? = null,
    /** A short-lived image URL; read again with the channel, never stored. */
    @SerialName("logo_url") val logoUrl: String? = null,
    val favorite: Boolean = false,
    val group: String? = null,
    @SerialName("logo_tone") val logoTone: String? = null,
    /** Why nobody can play the channel now; absent while it can be tried. */
    val unplayable: String? = null,
    /** What a search found the channel by; only in a list read with one. */
    val matched: TvSearchMatch? = null,
) {
    /** The server knows the stream cannot be played. A reason this app does not know is ignored. */
    val cannotPlay: Boolean get() = unplayable == UNPLAYABLE_UNSUPPORTED

    companion object {
        const val UNPLAYABLE_UNSUPPORTED = "unsupported"
    }
}

/** Why a search lists a channel: its own name or number, what it has on, or what it has coming up. */
@Serializable
data class TvSearchMatch(
    val by: String = "",
    @SerialName("program_title") val programTitle: String? = null,
    @SerialName("program_start_at") val programStartAt: String? = null,
) {
    companion object {
        const val BY_UPCOMING = "upcoming"
    }
}

/** Where a page starts in the list it was cut from, and how long that list is. */
@Serializable
data class TvListPosition(
    val offset: Int = 0,
    val total: Int = 0,
)

@Serializable
data class TvChannelList(
    val items: List<TvChannel> = emptyList(),
    @SerialName("lineup_revision") val lineupRevision: String,
    val position: TvListPosition? = null,
)

/** One page of the channel list: [offset] counts from its start, [around] opens it at a channel. */
data class TvChannelQuery(val limit: Int, val offset: Int = 0, val around: String? = null)

/** A group of the source's channels, and how many of them the profile lists. */
@Serializable
data class TvGroup(
    val name: String,
    @SerialName("channel_count") val channelCount: Int = 0,
)

@Serializable
data class TvGroupList(
    val items: List<TvGroup> = emptyList(),
    @SerialName("lineup_revision") val lineupRevision: String,
    val page: TvPageInfo? = null,
) {
    /** Later pages could not be read. */
    val cutShort: Boolean get() = page?.hasMore == true
}

@Serializable
data class TvCollection(
    val id: String,
    val name: String,
    /** Empty for a collection that follows a source's group, however many channels it has. */
    @SerialName("channel_ids") val channelIds: List<String> = emptyList(),
    val hidden: Boolean = false,
    @SerialName("channel_count") val countedChannels: Int? = null,
) {
    val channelCount: Int get() = countedChannels ?: channelIds.size
}

@Serializable
data class TvCollectionList(
    val items: List<TvCollection> = emptyList(),
    @SerialName("lineup_revision") val lineupRevision: String,
)

@Serializable
data class TvProgram(
    val id: String,
    @SerialName("channel_id") val channelId: String = "",
    @SerialName("start_at") val startAt: String = "",
    @SerialName("end_at") val endAt: String = "",
    /** The movie's or the series' title. */
    val title: String = "",
    /** An episode's own title. */
    val subtitle: String? = null,
    @SerialName("season_number") val seasonNumber: Int? = null,
    @SerialName("episode_number") val episodeNumber: Int? = null,
    val categories: List<String> = emptyList(),
    val rating: String? = null,
    /** A broadcast of something as it happens. */
    @SerialName("is_live") val isLive: Boolean = false,
    @SerialName("is_premiere") val isPremiere: Boolean = false,
    @SerialName("is_new") val isNew: Boolean = false,
    val description: String? = null,
    val year: Int? = null,
    @SerialName("image_url") val imageUrl: String? = null,
    /** The catalog item the slot plays: on the program read, on on-now, and on a guide read with summaries. */
    @SerialName("media_item_id") val mediaItemId: String? = null,
    /** [LISTING_NONE] when no guide listing covers the time; [title] is then only the channel's name. */
    val listing: String? = null,
    /** What the program is, as the server names it; read through [programKind]. */
    val kind: String? = null,
    // The rest is only on the program read, and an older server leaves most of it out.
    /** "7.5/10", "3.5/5" or a bare number up to 10, to show as it is. */
    @SerialName("star_rating") val starRating: String? = null,
    val credits: List<TvCredit> = emptyList(),
    /** The day an episode first aired; only with a full date. */
    @SerialName("air_date") val airDate: String? = null,
    /** The day something that is no episode came out. Never together with [airDate]. */
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("is_repeat") val isRepeat: Boolean = false,
    /** What the library shows of a scheduled program, where the profile may see it. */
    val summary: TvProgramSummary? = null,
) {
    val hasListing: Boolean get() = listing != LISTING_NONE

    /** Null where the server can't tell, is too old to say, or names one this app does not know. */
    val programKind: TvProgramKind? get() = TvProgramKind.entries.firstOrNull { it.wire == kind }

    /** The one thing the title is marked with. A broadcast is live only while it is on ([onAir]). */
    fun mark(onAir: Boolean): ProgramMark? = when {
        isLive && onAir -> ProgramMark.Live
        isPremiere -> ProgramMark.Premiere
        isNew -> ProgramMark.New
        else -> null
    }

    companion object {
        const val LISTING_NONE = "none"
    }
}

/** Someone the guide or the library credits on a program. */
@Serializable
data class TvCredit(
    val role: String = "",
    val name: String = "",
    /** Whom an actor plays. */
    val character: String? = null,
)

enum class ProgramMark { Live, Premiere, New }

/** The types of program, in the order they are listed in. */
enum class TvProgramKind(val wire: String) {
    Movie("movie"),
    Series("series"),
    Sports("sports"),
    News("news"),
    Kids("kids"),
    Music("music"),
    Documentary("documentary"),
    Shopping("shopping"),
}

/**
 * What the catalog shows of a program's item, as the acting profile may see
 * it: the members of a catalog card. Artwork URLs are signed and expire.
 */
@Serializable
data class TvProgramSummary(
    @SerialName("media_item_id") val mediaItemId: String = "",
    /** `movie` or `episode`. */
    val type: String = "",
    /** The item's own title: the movie's, or the episode's. */
    val title: String = "",
    @SerialName("series_title") val seriesTitle: String? = null,
    @SerialName("season_number") val seasonNumber: Int? = null,
    @SerialName("episode_number") val episodeNumber: Int? = null,
    val year: Int? = null,
    /** The item's length in minutes; a slot's length is its own start and end. */
    val runtime: Int? = null,
    @SerialName("content_rating") val contentRating: String? = null,
    val genres: List<String> = emptyList(),
    val overview: String? = null,
    @SerialName("backdrop_url") val backdropUrl: String? = null,
    @SerialName("backdrop_thumbhash") val backdropThumbhash: String? = null,
    @SerialName("poster_url") val posterUrl: String? = null,
    @SerialName("poster_thumbhash") val posterThumbhash: String? = null,
    @SerialName("logo_url") val logoUrl: String? = null,
) {
    /** What a card is headed with: the series for an episode, else the title. */
    val heading: String get() = seriesTitle?.takeIf { it.isNotBlank() } ?: title
}

/** A program on air or next, with its summary when the profile may read one. */
@Serializable
data class TvOnNowSlot(
    val program: TvProgram,
    val summary: TvProgramSummary? = null,
)

/** One channel of `GET /api/v2/tv/on-now`. A channel with nothing to play has no [now]. */
@Serializable
data class TvOnNowItem(
    val channel: TvChannel,
    val now: TvOnNowSlot? = null,
    val next: TvOnNowSlot? = null,
    /** The programs after the one on air, the first of them [next]; only where [TvOnNowQuery.upcoming] asked for them. */
    val upcoming: List<TvOnNowSlot>? = null,
)

@Serializable
data class TvOnNowPage(
    val items: List<TvOnNowItem> = emptyList(),
    @SerialName("lineup_revision") val lineupRevision: String = "",
    /** The instant of the read's first page; later pages report the same one. */
    @SerialName("server_time") val serverTime: String = "",
    @SerialName("utc_offsets") val utcOffsets: List<TvUtcOffset> = emptyList(),
    val position: TvListPosition? = null,
    /** Names the matches of a search; pages of one search combine only while it stays the same. */
    @SerialName("search_revision") val searchRevision: String? = null,
    /** The server is still indexing programs: the search may find more in a moment. */
    @SerialName("search_partial") val searchPartial: Boolean = false,
)

data class TvOnNowQuery(
    val limit: Int,
    /** Opens the page at this place in the list. Never sent with [around]. */
    val offset: Int = 0,
    /** Opens the page with this channel near its middle. */
    val around: String? = null,
    val collectionId: String? = null,
    val favoritesOnly: Boolean = false,
    val backdropWidth: Int? = null,
    val search: String = "",
    val group: String? = null,
    val channelId: String? = null,
    /** How many later programs each channel lists, five at most. A server that doesn't know it lists none. */
    val upcoming: Int? = null,
    /** Keeps the channels that show this type of program now. A server that doesn't know it keeps them all. */
    val programKind: TvProgramKind? = null,
)

@Serializable
data class TvGuideCell(
    @SerialName("start_at") val startAt: String,
    @SerialName("end_at") val endAt: String,
    val status: String,
    val program: TvProgram? = null,
    val block: TvGuideBlock? = null,
) {
    companion object {
        const val STATUS_PROGRAM = "program"
        const val STATUS_UNAVAILABLE = "unavailable"

        /** A run of short programs the server sends as one entry, [TvGuideCell.block]. */
        const val STATUS_BLOCK = "block"
    }
}

/** A run of short programs: its own span, which the window can cut, and how many there are. */
@Serializable
data class TvGuideBlock(
    @SerialName("start_at") val startAt: String,
    @SerialName("end_at") val endAt: String,
    @SerialName("program_count") val programCount: Int = 0,
)

@Serializable
data class TvGuideRow(
    val channel: TvChannel,
    val cells: List<TvGuideCell> = emptyList(),
)

@Serializable
data class TvPageInfo(
    @SerialName("has_more") val hasMore: Boolean = false,
    @SerialName("next_cursor") val nextCursor: String? = null,
)

/** One page of `GET /api/v2/tv/guide`. [end] can be earlier than the request asked for. */
@Serializable
data class TvGuidePage(
    val items: List<TvGuideRow> = emptyList(),
    @SerialName("lineup_revision") val lineupRevision: String,
    val start: String,
    val end: String,
    @SerialName("server_time") val serverTime: String,
    /** With `include=summary`: each program's summary, keyed by its `media_item_id`. */
    val summaries: Map<String, TvProgramSummary> = emptyMap(),
    /** What the profile zone's offset from UTC is at every instant the page names. */
    @SerialName("utc_offsets") val utcOffsets: List<TvUtcOffset> = emptyList(),
    val position: TvListPosition? = null,
    @SerialName("search_revision") val searchRevision: String? = null,
    @SerialName("search_partial") val searchPartial: Boolean = false,
)

/** From [from] on, [utcOffsetSeconds] is added to UTC to get the profile's wall time. */
@Serializable
data class TvUtcOffset(
    val from: String,
    @SerialName("utc_offset_seconds") val utcOffsetSeconds: Int,
)

/**
 * `POST /api/v2/tv/channels/{id}/tune`: what the acting profile gets on a channel now. [status] is `on_air`
 * with a file, `unavailable`, or `session_required` for a live channel, which is not played this way.
 */
@Serializable
data class TvTune(
    val status: String,
    @SerialName("server_time") val serverTime: String,
    @SerialName("lineup_revision") val lineupRevision: String,
    @SerialName("file_id") val fileId: String? = null,
    /** The catalog item [fileId] is a file of. */
    @SerialName("media_item_id") val mediaItemId: String? = null,
    @SerialName("start_position_seconds") val startPositionSeconds: Double? = null,
    @SerialName("slot_end_at") val slotEndAt: String? = null,
    val program: TvProgram? = null,
    @SerialName("retry_after_seconds") val retryAfterSeconds: Int? = null,
) {
    companion object {
        const val STATUS_ON_AIR = "on_air"
    }
}

/** One guide request. */
data class TvGuideQuery(
    val startMs: Long,
    val endMs: Long,
    val limit: Int,
    /** Opens the page at this place in the list. Never sent with [around]. */
    val offset: Int = 0,
    /** Opens the page with this channel near its middle. */
    val around: String? = null,
    val collectionId: String? = null,
    val favoritesOnly: Boolean = false,
    /** Reads this one channel's row. Never sent with [collectionId] or [favoritesOnly]. */
    val channelId: String? = null,
    /** Adds `media_item_id` to each program and the page's summaries. */
    val includeSummary: Boolean = false,
    val backdropWidth: Int? = null,
    val search: String = "",
    val group: String? = null,
)

/** Display rows only. Editing a profile's layout remains a web action. */
@Serializable
data class TvHomeRows(val items: List<TvHomeRow> = emptyList())

@Serializable
data class TvHomeRow(
    val id: String,
    val source: String,
    @SerialName("item_limit") val itemLimit: Int,
    val available: Boolean,
    val hidden: Boolean,
    val title: String = "",
    val after: String? = null,
    @SerialName("collection_id") val collectionId: String? = null,
    val group: String? = null,
)
