package org.siloserver.silo.tv.ui.screens.detail

import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.SubtitleTrack
import org.siloserver.silo.playback.audioTrackFingerprint
import org.siloserver.silo.playback.subtitleTrackFingerprint
import org.siloserver.silo.repository.port.OutboxHandle
import org.siloserver.silo.repository.port.UserItemStatePort
import org.siloserver.silo.repository.port.WriteOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TvTrackSelectionPersistenceTest {
    @Test
    fun aRememberedSessionTrackYieldsToTheNewerSeriesChoice() {
        // Episode tracks: English (0), Japanese (1); subtitles: English (0), English SDH (1).
        val version = FileVersion(
            fileId = 4,
            audioTracks = listOf(AudioTrack(language = "eng", codec = "eac3"), AudioTrack(language = "jpn", codec = "ac3")),
            subtitleTracks = listOf(
                SubtitleTrack(index = 2, language = "eng", codec = "subrip", title = "English"),
                SubtitleTrack(index = 3, language = "eng", codec = "subrip", title = "SDH"),
            ),
            effectiveAudioTrackIndex = 1,
        )
        val sdh = org.siloserver.silo.model.playback.SubtitleTrackSignature(
            source = "embedded", language = "en", codec = "subrip", label = "SDH", hearingImpaired = true,
        )
        val detail = org.siloserver.silo.model.catalog.ItemDetail(
            contentId = "e04", type = "episode", title = "E4", seriesId = "show",
            versions = listOf(version), effectiveSubtitleMode = "always", effectiveSubtitleTrackSignature = sdh,
        )

        // The last playback ended on English / Off; the series now holds Japanese + SDH.
        assertEquals(null to null, sessionTracksConsistentWithSeriesChoice(detail, version, audio = 0, subtitle = -1))
        // Values that agree with the series choice stay.
        assertEquals(1 to 1, sessionTracksConsistentWithSeriesChoice(detail, version, audio = 1, subtitle = 1))
        // No series subtitle choice: the session value stands.
        val noChoice = detail.copy(effectiveSubtitleTrackSignature = null)
        assertEquals(1 to 0, sessionTracksConsistentWithSeriesChoice(noChoice, version, audio = 1, subtitle = 0))
        // Off for the series: only Off agrees.
        val off = detail.copy(effectiveSubtitleMode = "off", effectiveSubtitleTrackSignature = null)
        assertEquals(1 to null, sessionTracksConsistentWithSeriesChoice(off, version, audio = 1, subtitle = 0))
    }

    @Test
    fun nextUpSelectionRecordsEpisodeFileAndCombinedSubtitleFingerprint() = runTest {
        val version = version()
        val payload = buildTrackSelectionPersistence(
            targetContentId = "episode-42",
            version = version,
            selectedAudioIndex = 1,
            selectedSubtitleIndex = 0,
        )
        val port = RecordingTrackSelectionPort()

        recordTrackSelection(port, payload)

        assertEquals("episode-42", port.contentId)
        assertEquals(22, port.fileId)
        assertEquals(audioTrackFingerprint(version.audioTracks!![1]), port.audioFingerprint)
        // Combined index 0 is the external catalog track at ordinal 1.
        assertEquals(subtitleTrackFingerprint(version.subtitleTracks!![1]), port.subtitleFingerprint)
    }

    @Test
    fun playbackReturnLeavesAudioToTheSeriesChoice() {
        val contentId = "episode-playback-return-audio"
        TvDetailTrackSelectionSession.remember(IDENTITY, contentId, fileId = 22, audio = 1, subtitle = 0)

        TvDetailTrackSelectionSession.rememberPlaybackReturn(
            identityGeneration = IDENTITY,
            contentId = contentId,
            fileId = 22,
            audio = null,
            subtitle = 2,
            positionSeconds = 37.0,
            durationSeconds = 120.0,
        )

        // The player does not report audio, and the viewer may have picked
        // again there: the page's older pick must not come back as a selection.
        assertNull(TvDetailTrackSelectionSession.recall(IDENTITY, contentId)?.audio)
        assertEquals(2, TvDetailTrackSelectionSession.recall(IDENTITY, contentId)?.subtitle)
    }

    @Test
    fun anotherProfileStartsWithoutThePicksOfTheLast() {
        fun playedByTheFirst() = TvDetailTrackSelectionSession.rememberPlaybackReturn(
            identityGeneration = IDENTITY,
            contentId = "movie",
            fileId = 22,
            audio = null,
            subtitle = 2,
            positionSeconds = 37.0,
            durationSeconds = 120.0,
        )

        playedByTheFirst()
        assertNull(TvDetailTrackSelectionSession.consumePlaybackReturn(IDENTITY + 1, "movie"))

        playedByTheFirst()
        assertNull(TvDetailTrackSelectionSession.recall(IDENTITY + 1, "movie"))

        playedByTheFirst()
        assertEquals(37.0, TvDetailTrackSelectionSession.consumePlaybackReturn(IDENTITY, "movie")?.positionSeconds)
    }

    private fun version() = FileVersion(
        fileId = 22,
        audioTracks = listOf(
            AudioTrack(index = 4, codec = "aac", language = "eng"),
            AudioTrack(index = 9, codec = "ac3", language = "jpn", title = "Commentary"),
        ),
        subtitleTracks = listOf(
            SubtitleTrack(index = 10, codec = "srt", language = "eng"),
            SubtitleTrack(index = 0, codec = "srt", language = "fre", external = true),
            SubtitleTrack(index = 11, codec = "ass", language = "jpn"),
        ),
    )
}

private const val IDENTITY = 1L

private class RecordingTrackSelectionPort : UserItemStatePort {
    var contentId: String? = null
    var fileId: Int? = null
    var audioFingerprint: String? = null
    var subtitleFingerprint: String? = null

    override suspend fun recordWatched(contentId: String, watched: Boolean) = OutboxHandle.NONE
    override suspend fun recordFavorite(contentId: String, favorite: Boolean) = OutboxHandle.NONE
    override suspend fun recordRating(contentId: String, rating: Int?) = OutboxHandle.NONE
    override suspend fun resolve(handle: OutboxHandle, outcome: WriteOutcome) = Unit

    override suspend fun recordAudioTrackSelection(
        contentId: String,
        fileId: Int,
        audioFingerprint: String?,
    ) {
        this.contentId = contentId
        this.fileId = fileId
        this.audioFingerprint = audioFingerprint
    }

    override suspend fun recordSubtitleTrackSelection(
        contentId: String,
        fileId: Int,
        subtitleFingerprint: String?,
    ) {
        this.contentId = contentId
        this.fileId = fileId
        this.subtitleFingerprint = subtitleFingerprint
    }
}
