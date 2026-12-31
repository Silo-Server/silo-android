package org.siloserver.silo.common.player.video

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.SubtitleTrack
import org.siloserver.silo.model.catalog.VideoTrack
import org.siloserver.silo.model.playback.PlayerSubtitleInfo

class EpisodeSelectionHandoffTest {
    @Test
    fun versionSwitchMapsManualAudioByIdentityInsteadOfOrdinal() {
        val source = listOf(
            AudioTrack(codec = "aac", channels = 2, language = "eng", title = "English"),
            AudioTrack(codec = "truehd", channels = 8, language = "jpn", title = "Japanese Atmos"),
        )
        val target = listOf(
            AudioTrack(codec = "truehd", channels = 8, language = "jpn", title = "Japanese Atmos"),
            AudioTrack(codec = "aac", channels = 2, language = "eng", title = "English"),
        )

        assertEquals(0, resolveAudioSelectionAcrossVersions(source, 1, target))
        assertNull(resolveAudioSelectionAcrossVersions(source, null, target))
    }

    @Test
    fun startOverKeepsThePickedTracksWhenTheFirstPartOrdersThemDifferently() {
        val french = AudioTrack(codec = "aac", channels = 2, language = "fra")
        val english = AudioTrack(codec = "aac", channels = 2, language = "eng")
        val frenchText = SubtitleTrack(codec = "srt", language = "fra")
        val englishText = SubtitleTrack(codec = "srt", language = "eng")
        val first = FileVersion(fileId = 1, audioTracks = listOf(english, french),
            subtitleTracks = listOf(frenchText, englishText.copy(external = true)))
        val second = FileVersion(fileId = 2, audioTracks = listOf(french, english), subtitleTracks = listOf(frenchText, englishText))
        val parts = listOf(first, second)

        assertEquals(1, startOverAudioIndex(parts, second, startFileId = 1, picked = 0))
        // The first part's external track counts before its embedded one.
        assertEquals(1, startOverSubtitleIndex(parts, second, startFileId = 1, picked = 0))
        assertEquals(0, startOverSubtitleIndex(parts, second, startFileId = 1, picked = 1))
        assertEquals(-1, startOverSubtitleIndex(parts, second, startFileId = 1, picked = -1))
        // The displayed file itself, or no file, keeps the pick.
        assertEquals(0, startOverAudioIndex(parts, second, startFileId = 2, picked = 0))
        assertEquals(0, startOverAudioIndex(parts, second, startFileId = null, picked = 0))
        // Tracks nothing tells apart stay in their place.
        val alike = FileVersion(fileId = 3, audioTracks = listOf(english, english))
        assertEquals(1, startOverAudioIndex(listOf(alike, alike.copy(fileId = 4)), alike.copy(fileId = 4), startFileId = 3, picked = 1))
    }

    @Test
    fun sourceUsesCodecBeforeDynamicRangeAndContainerWhenCriteriaConflict() {
        val source = version(
            fileId = 101,
            resolution = "2160p",
            codec = "hevc",
            hdr = true,
            container = "mkv",
            hdrFormat = "Dolby Vision",
        )
        val targets = listOf(
            version(201, "2160p", "h264", hdr = true, container = "mkv", hdrFormat = "Dolby Vision"),
            version(202, "2160p", "hevc", hdr = false, container = "mp4"),
        )

        assertEquals(
            202,
            resolveEpisodeSourceIntent(captureEpisodeSourceIntent(source), targets),
        )
    }

    @Test
    fun ambiguousBestSourceFallsBackToAutomaticSelection() {
        val source = version(101, "2160p", "hevc", hdr = true, container = "mkv")
        val targets = listOf(
            version(201, "2160p", "hevc", hdr = true, container = "mkv"),
            version(202, "2160p", "hevc", hdr = true, container = "mkv"),
        )

        assertNull(resolveEpisodeSourceIntent(captureEpisodeSourceIntent(source), targets))
    }

    @Test
    fun subtitleAccessibilityOutranksFormatAndSourceKind() {
        val intent = captureEpisodeSubtitleIntent(
            selectedTrackIndex = 7,
            subtitles = listOf(
                subtitle(7, "en", "srt", "English", "external", forced = false),
            ),
        )

        val resolved = resolveEpisodeSubtitleIntent(
            intent,
            targetSubtitles = listOf(
                subtitle(2, "en", "srt", "English SDH", "external", forced = false),
                subtitle(9, "eng", "webvtt", "English", "embedded", forced = false),
            ),
        )

        assertEquals(9, resolved.trackIndex)
    }

    @Test
    fun unavailableExplicitSubtitleUsesProfileAutoWithoutTargetDurableRestore() {
        val resolved = resolveEpisodeSubtitleIntent(
            EpisodeSubtitleIntent(
                mode = EpisodeSubtitleMode.TRACK,
                language = "nl",
                codecFamily = "subrip",
                external = true,
            ),
            targetSubtitles = listOf(
                subtitle(4, "en", "srt", "English", "external", forced = false),
            ),
        )

        assertNull(resolved.trackIndex)
        assertTrue(resolved.intentSpecified)
    }

    @Test
    fun aForcedTrackDoesNotCarryAFullChoiceWhenTheFallbackLanguageHasAFullTrack() {
        val picked = subtitle(1, "nl", "srt", "Dutch", "embedded", forced = false)
        val intent = captureEpisodeSubtitleIntent(1, listOf(picked))
        val forced = subtitle(3, "nl", "srt", "Dutch (Forced)", "embedded", forced = true)
        val english = subtitle(4, "en", "srt", "English", "embedded", forced = false)
        fun carried(targets: List<PlayerSubtitleInfo>, fallback: String?, preferred: String? = "nl", mode: String = "always") =
            resolveEpisodeSubtitleIntent(intent, targets, preferred, mode, fallback).trackIndex

        assertNull(carried(listOf(forced, english), "en"))
        assertEquals(3, carried(listOf(forced, english), null))
        assertEquals(3, carried(listOf(forced, english), "nl-BE"))
        assertEquals(3, carried(listOf(forced, english.copy(forced = true)), "en"))
        assertEquals(1, carried(listOf(forced, english, picked), "en"))
        // The choice was never saved, so Auto could pick something else, or nothing.
        assertEquals(3, carried(listOf(forced, english), "en", mode = "auto"))
        assertEquals(3, carried(listOf(forced, english), "en", preferred = "fr"))
        assertEquals(3, carried(listOf(forced, english), "en", preferred = null))
    }

    private fun version(
        fileId: Int,
        resolution: String,
        codec: String,
        hdr: Boolean,
        container: String,
        hdrFormat: String? = null,
    ) = FileVersion(
        fileId = fileId,
        resolution = resolution,
        codecVideo = codec,
        hdr = hdr,
        container = container,
        videoTracks = listOf(
            VideoTrack(
                codec = codec,
                hdr = hdr,
                hdrFormat = hdrFormat,
            ),
        ),
    )

    private fun subtitle(
        index: Int,
        language: String,
        codec: String,
        label: String,
        source: String,
        forced: Boolean,
    ) = PlayerSubtitleInfo(
        index = index,
        language = language,
        codec = codec,
        label = label,
        source = source,
        forced = forced,
        url = "/subtitles/$index",
    )
}
