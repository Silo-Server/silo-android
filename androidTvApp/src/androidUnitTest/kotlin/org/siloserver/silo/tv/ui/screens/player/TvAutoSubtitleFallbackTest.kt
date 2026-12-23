package org.siloserver.silo.tv.ui.screens.player

import androidx.media3.common.MimeTypes
import kotlin.test.Test
import kotlin.test.assertEquals
import org.siloserver.silo.model.playback.PlayerSubtitleInfo

/**
 * The player's Auto fallback — the only path left for launches that carried no
 * decision (deep link, cast, remote start, recovery).
 *
 * It used to rank Media3's MOUNTED text tracks, so an external sidecar the
 * initial plan never mounted could not be a candidate at all: on an
 * English/Always profile the lone mounted PGS track won by default while the
 * detail row had previewed the SRT. It resolves over the server inventory now.
 */
class TvAutoSubtitleFallbackTest {

    private val pgsRow = PlayerSubtitleInfo(
        index = 1,
        language = "eng",
        codec = "pgs",
        label = "English (SDH)",
        source = "embedded",
        url = "",
        catalogLabel = "English (SDH)",
        catalogSource = "embedded",
    )

    private val sidecarRow = PlayerSubtitleInfo(
        index = 0,
        language = "eng",
        codec = "srt",
        label = "English",
        source = "external",
        url = "https://silo.example/stream/s1/subtitles/0.vtt",
        catalogLabel = "English",
        catalogSource = "external",
    )

    /** Only the embedded PGS track is mounted — the sidecar is not in the media item yet. */
    private val mountedPgsOnly = listOf(
        PlayerTrackEntry(
            index = 0,
            label = "English (SDH)",
            language = "en",
            isSelected = false,
            codecOrMime = MimeTypes.APPLICATION_PGS,
        ),
    )

    @Test
    fun theFallbackPrefersAnUnmountedPlainExternalTrackOverTheMountedSdhOne() {
        // The SRT wins because the mounted PGS track is SDH, not because it is
        // a bitmap.
        val identity = resolveTvAutoSubtitleIdentity(
            audioTracks = emptyList(),
            subtitleTracks = mountedPgsOnly,
            subtitleRows = listOf(sidecarRow, pgsRow),
            preferredLanguage = "en",
            subtitleMode = "always",
            showForced = true,
        )

        assertEquals(tvSubtitleIdentity(sidecarRow), identity)
    }

    @Test
    fun theFallbackJudgesTheAudioThePlaybackWillPlayNotTheFilesDefault() {
        // Dual Audio: German is the file's default and still selected in the
        // first snapshot; the plan chose English. English audio with an
        // English/Auto profile and forced on means the forced track only.
        fun row(index: Int, label: String, language: String, forced: Boolean = false) = PlayerSubtitleInfo(
            index = index, language = language, codec = "subrip", label = label, source = "embedded",
            forced = forced, url = "https://silo.example/stream/s1/subtitles/$index.vtt",
            catalogLabel = label, catalogSource = "embedded",
        )
        val full = row(0, "English SRT", "en")
        val forced = row(1, "English Forced", "en", forced = true)
        val german = row(2, "German SRT", "de")
        val firstSnapshot = listOf(
            PlayerTrackEntry(index = 0, label = "deu", language = "de", isSelected = true),
            PlayerTrackEntry(index = 1, label = "eng", language = "en", isSelected = false),
        )
        fun resolve(intended: String?) = resolveTvAutoSubtitleIdentity(
            audioTracks = firstSnapshot,
            subtitleTracks = emptyList(),
            subtitleRows = listOf(full, forced, german),
            preferredLanguage = "en",
            subtitleMode = "auto",
            showForced = true,
            intendedAudioLanguage = intended,
        )

        assertEquals(tvSubtitleIdentity(forced), resolve("eng"))
        // Unknown intent still reads the mounted selection, as before.
        assertEquals(tvSubtitleIdentity(full), resolve(null))
    }
}
