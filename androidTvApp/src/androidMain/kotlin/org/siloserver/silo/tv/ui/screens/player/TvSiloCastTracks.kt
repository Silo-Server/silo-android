package org.siloserver.silo.tv.ui.screens.player

import android.content.res.Resources
import org.siloserver.silo.cast.SiloCastTrack
import org.siloserver.silo.common.player.video.mountedAudioFor
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.player.meaningfulAudioTitle
import org.siloserver.silo.player.subtitleTrackLabelParts
import org.siloserver.silo.player.titleWithoutSdhWords
import org.siloserver.silo.player.trackLanguageEnglishName
import org.siloserver.silo.tv.ui.screens.detail.TvPlaybackFormatting
import org.siloserver.silo.tv.ui.screens.detail.TvPlaybackText
import java.util.Locale

/**
 * The Audio and Subtitles menus a phone remote shows: the rows of the TV's own
 * menus. Media3's tracks can't stand in for them. A converted stream carries
 * one unnamed audio track, and a separate subtitle file is not a track until
 * it plays.
 *
 * Titles are sent to the phone, so they stay English (D44).
 *
 * A track's id is its place in the menu plus that menu's own number. A pick can
 * arrive after the menu changed (the next episode, another order), so one with
 * an id of an earlier menu finds nothing.
 *
 * The receiver reads the player's state every second on the main thread, so
 * each list is kept until what it was built from changes. Main thread only.
 */
internal class TvSiloCastTracks {
    private data class SubtitleRow(val option: TvSubtitleHudOption, val title: String, val language: String?)

    private var audioVersion: FileVersion? = null
    private var audio: List<SiloCastTrack> = emptyList()
    private var subtitleFileId: Int? = null
    private var subtitleRows: List<PlayerSubtitleInfo>? = null
    private var mountedTracks: List<PlayerTrackEntry>? = null
    private var preferredLanguage: String? = null
    private var subtitles: List<SubtitleRow> = emptyList()
    private var firstSubtitleId = 0L

    /** The playing version's tracks, in the order the server and `remoteSelectAudio` number them. */
    fun audio(state: TvPlayerViewModel.UiState): List<SiloCastTrack> {
        val version = state.playingVersion()
        if (version != audioVersion) {
            audioVersion = version
            val tracks = version?.audioTracks.orEmpty()
            val firstId = nextMenuFirstId()
            audio = tracks.mapIndexed(::audioName).titles().mapIndexed { ordinal, title ->
                SiloCastTrack(kind = "audio", trackId = firstId + ordinal, title = title, detail = tracks[ordinal].language)
            }
        }
        return audio
    }

    /**
     * The checked audio row: what plays. A pick moves the check once the
     * player is on it, and a refused one leaves it. The plan alone can't tell:
     * a track of the original file is switched without a new one.
     */
    fun selectedAudioId(state: TvPlayerViewModel.UiState): Long? {
        val version = state.playingVersion()
        val tracks = version?.audioTracks.orEmpty()
        val planOrdinal = state.playbackPlan?.selectedTracks?.audioIndex
        val playing = state.desiredAudioOrdinal?.takeIf { state.desiredAudioConfirmed }
            ?: state.audioTracks.firstOrNull { it.isSelected }?.let { selected ->
                val mounted = state.audioTracks.map { it.toMountedAudioTrack() }
                tracks.indices.firstOrNull { ordinal ->
                    mountedAudioFor(tracks, ordinal, mounted, state.playbackPlan?.delivery, planOrdinal)?.ordinal == selected.index
                }
            }
            ?: planOrdinal
        return TvPlaybackFormatting.effectiveAudioOrdinal(tracks, playing, version)?.let { audio(state)[it].trackId }
    }

    /** The audio ordinal a remote's pick of [trackId] plays, or null when it was made in an earlier menu. */
    fun pickedAudio(state: TvPlayerViewModel.UiState, trackId: Long): Int? =
        audio(state).indexOfFirst { it.trackId == trackId }.takeIf { it >= 0 }

    /** Every subtitle the TV's menu can play. The remote has no way to show a row as unavailable. */
    fun subtitles(state: TvPlayerViewModel.UiState, resources: Resources): List<SiloCastTrack> =
        rows(state, resources).mapIndexed { position, row ->
            SiloCastTrack(kind = "subtitle", trackId = firstSubtitleId + position, title = row.title, detail = row.language)
        }

    /** The checked subtitle row, or null for Off: what plays. A pick moves the check once it is applied. */
    fun selectedSubtitleId(state: TvPlayerViewModel.UiState, resources: Resources): Long? =
        rows(state, resources).indexOfFirst { it.option.plays(state.committedSubtitleIdentity) }
            .takeIf { it >= 0 }?.let { firstSubtitleId + it }

    /** What a remote's pick of [trackId] (null for Off) plays, or null when it was made in an earlier menu. */
    fun pickedSubtitle(state: TvPlayerViewModel.UiState, trackId: Long?, resources: Resources): SubtitleIdentity? {
        if (trackId == null || trackId < 0) return SubtitleIdentity.Off
        return rows(state, resources).getOrNull((trackId - firstSubtitleId).toInt())
            ?.option?.picked(state.committedSubtitleIdentity)
    }

    private fun rows(state: TvPlayerViewModel.UiState, resources: Resources): List<SubtitleRow> {
        val fileId = state.playingFileId()
        if (fileId == subtitleFileId && state.subtitleUrls === subtitleRows && state.subtitleTracks === mountedTracks &&
            state.preferredTextLanguage == preferredLanguage
        ) {
            return subtitles
        }
        subtitleRows = state.subtitleUrls
        mountedTracks = state.subtitleTracks
        preferredLanguage = state.preferredTextLanguage
        val serverRows = state.subtitleUrls.associateBy(::tvSubtitleIdentity)
        val playerTracks = state.subtitleTracks.associateBy(::tvSubtitleIdentity)
        val named = buildTvSubtitleHudOptions(state.subtitleUrls, state.subtitleTracks, preferredLanguage, resources)
            .filterNot { it.unplayable || it.identity == SubtitleIdentity.Off }
            .mapIndexedNotNull { position, option ->
                val row = serverRows[option.identity]
                val track = playerTracks[option.identity]
                when {
                    row != null -> option to subtitleName(position, row)
                    track != null -> option to subtitleName(track)
                    else -> null
                }
            }
        val listed = named.map { it.second }.titles().mapIndexed { index, title ->
            val option = named[index].first
            SubtitleRow(option, title, serverRows[option.identity]?.language ?: playerTracks[option.identity]?.language)
        }
        // The player also reports its tracks again when only the selection changed: the same menu keeps its ids.
        if (fileId != subtitleFileId || listed != subtitles) firstSubtitleId = nextMenuFirstId()
        subtitleFileId = fileId
        subtitles = listed
        return listed
    }

    private companion object {
        /** More ids than a menu has rows. */
        const val IDS_PER_MENU = 1_000L

        /** Counts the menus of every player screen, so that no two share an id. */
        var menus = 0L

        fun nextMenuFirstId(): Long = ++menus * IDS_PER_MENU
    }
}

private fun TvPlayerViewModel.UiState.playingFileId(): Int? = selectedFileId ?: mediaFileId

private fun TvPlayerViewModel.UiState.playingVersion(): FileVersion? =
    fileVersions.firstOrNull { it.fileId == playingFileId() }

/** A track's name, and what tells it from others with the same name. */
private class RemoteTrackName(
    val name: String,
    val detail: String?,
    val format: String,
    val flags: List<String> = emptyList(),
) {
    fun title(withFormat: Boolean): String {
        val qualifiers = listOfNotNull(detail, format.takeIf { withFormat && it.isNotEmpty() && it != name }) + flags
        return if (qualifiers.isEmpty()) name else "$name (${qualifiers.joinToString(", ")})"
    }
}

/**
 * Apple TV's titles for a remote: "English", "English (Commentary)". Tracks
 * that would read the same also get their format, then a number.
 */
private fun List<RemoteTrackName>.titles(): List<String> {
    val short = map { it.title(withFormat = false) }
    val shortCounts = short.groupingBy { it }.eachCount()
    val full = mapIndexed { index, track ->
        if (shortCounts.getValue(short[index]) > 1) track.title(withFormat = true) else short[index]
    }
    val fullCounts = full.groupingBy { it }.eachCount()
    val seen = mutableMapOf<String, Int>()
    return full.map { title ->
        if (fullCounts.getValue(title) == 1) return@map title
        val number = (seen[title] ?: 0) + 1
        seen[title] = number
        "$title $number"
    }
}

private fun audioName(ordinal: Int, track: AudioTrack): RemoteTrackName {
    val title = meaningfulAudioTitle(track.title, track.language, Locale.US)
    val name = trackLanguageEnglishName(track.language) ?: title ?: "Track ${ordinal + 1}"
    return RemoteTrackName(
        name = name,
        detail = title.takeUnless { it == name },
        format = listOfNotNull(
            TvPlaybackFormatting.normalizedAudioCodec(track.codec),
            TvPlaybackFormatting.compactAudioLayout(track, TvPlaybackText.English),
        ).joinToString(" "),
    )
}

private fun subtitleName(position: Int, row: PlayerSubtitleInfo): RemoteTrackName = subtitleName(
    unnamed = "Subtitle ${position + 1}",
    rawLabel = row.catalogLabel ?: row.label,
    language = row.language,
    codec = row.codec,
    forced = row.forced == true,
    hearingImpaired = row.hearingImpaired == true,
    external = (row.catalogSource ?: row.source) == "external",
)

private fun subtitleName(track: PlayerTrackEntry): RemoteTrackName = subtitleName(
    unnamed = track.displayLabel,
    rawLabel = track.label,
    language = track.language,
    codec = track.codecOrMime,
    forced = track.isForced,
    hearingImpaired = track.isHearingImpaired,
    external = false,
)

private fun subtitleName(
    unnamed: String,
    rawLabel: String?,
    language: String?,
    codec: String?,
    forced: Boolean,
    hearingImpaired: Boolean,
    external: Boolean,
): RemoteTrackName {
    val parts = subtitleTrackLabelParts(rawLabel, language, codec, forced, Locale.US, hearingImpaired)
    // A track only the player knows has a MIME type for a codec, which is no name to show.
    val format = parts.format ?: subtitleFormatShortName(codec?.takeUnless { '/' in it })
    // The SDH mark is added once, after the title, as in the TV's own menu.
    val descriptor = if (parts.sdh) titleWithoutSdhWords(parts.descriptor) else parts.descriptor
    val name = parts.languageName ?: descriptor ?: format ?: unnamed
    return RemoteTrackName(
        name = name,
        detail = parts.aiKind?.displayName ?: descriptor.takeUnless { it == name },
        format = listOfNotNull(format.takeUnless { it == name }, parts.provider, "External".takeIf { external }).joinToString(" "),
        flags = listOfNotNull("Forced".takeIf { parts.forced }, "SDH".takeIf { parts.sdh }),
    )
}
