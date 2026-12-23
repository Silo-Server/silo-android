package org.siloserver.silo.tv.ui.screens.detail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.SubtitleTrack
import org.siloserver.silo.tv.ui.navigation.TvSubtitleLaunchSelection
import org.siloserver.silo.tv.ui.navigation.tvPlayDestinationFor
import org.siloserver.silo.tv.ui.screens.player.resolveTvPlaybackStartSelection
import org.siloserver.silo.tv.ui.screens.player.resolveTvServerSubtitleTrackIndex

/**
 * Play must launch with exactly the subtitle the detail row is displaying.
 *
 * The Auto case used to hand over nothing: no `subtitle_track_index` in the
 * start request, no sidecar in the initial media item, and a player that then
 * re-derived Auto over Media3's mounted tracks — where the external SRT the row
 * had previewed did not exist. The row's own answer travels now, tagged so an
 * auto-resolved pick is never mistaken for the viewer's own.
 */
class TvSubtitleLaunchHandoffTest {

    private val autoEnglishAlways = TvPlaybackFormatting.SubtitleAutoContext(
        preferredLanguage = "en",
        mode = "always",
        showForced = true,
        audioLanguage = "eng",
    )

    /** The Shield repro: embedded PGS "English (SDH)" + an external English SRT. */
    private val pgsPlusSidecar = fileVersion(
        subtitles = listOf(
            subtitleTrack(index = 2, codec = "hdmv_pgs_subtitle", lang = "eng", title = "English (SDH)"),
            subtitleTrack(index = 0, codec = "srt", lang = "eng", external = true),
        ),
    )

    @Test
    fun autoHandsOverTheResolvedCombinedIndexAndFlagsItAsAutomatic() {
        val selection = TvPlaybackFormatting.subtitleLaunchSelection(
            version = pgsPlusSidecar,
            selectedSubtitleTrackIndex = null,
            autoContext = autoEnglishAlways,
        )

        // Externals occupy combined 0..n-1: the SRT sidecar is 0, the embedded
        // PGS track is 1.
        assertEquals(TvSubtitleLaunchSelection(0, autoResolved = true), selection)
    }

    @Test
    fun anExplicitPickTravelsAsTheViewersOwn() {
        val selection = TvPlaybackFormatting.subtitleLaunchSelection(
            version = pgsPlusSidecar,
            selectedSubtitleTrackIndex = 1,
            autoContext = autoEnglishAlways,
        )

        assertEquals(TvSubtitleLaunchSelection(1, autoResolved = false), selection)
    }

    @Test
    fun theRouteCarriesTheIndexAndTheAutomaticFlag() {
        val route = tvPlayDestinationFor(
            itemType = "movie",
            contentId = "m-1",
            fileId = 7,
            resumePositionSeconds = null,
            audioTrackIndex = null,
            audioPickedThisSession = false,
            subtitleSelection = TvSubtitleLaunchSelection(0, autoResolved = true),
        )

        assertTrue(route.contains("subtitleTrackIndex=0"), route)
        assertTrue(route.contains("subtitleAutoResolved=true"), route)
    }

    @Test
    fun anAutoResolvedOffIsNotSentToTheServer() {
        // -1 is the client-side "explicit Off"; the server rejects it.
        assertNull(
            resolveTvServerSubtitleTrackIndex(
                episodeSelectionHandoff = null,
                resolvedEpisodeSelection = resolveTvPlaybackStartSelection(
                    preferredFileId = null,
                    episodeSelectionHandoff = null,
                    targetVersions = listOf(pgsPlusSidecar),
                    targetLastFileId = null,
                    preferredQuality = null,
                ),
                requestedSubtitleTrackIndex = -1,
            ),
        )
    }

    private fun fileVersion(subtitles: List<SubtitleTrack>): FileVersion =
        FileVersion(fileId = 1, subtitleTracks = subtitles)

    private fun subtitleTrack(
        index: Int = 0,
        codec: String? = null,
        lang: String? = null,
        title: String? = null,
        external: Boolean = false,
    ): SubtitleTrack = SubtitleTrack(
        index = index,
        codec = codec,
        language = lang,
        title = title,
        external = external,
    )
}
