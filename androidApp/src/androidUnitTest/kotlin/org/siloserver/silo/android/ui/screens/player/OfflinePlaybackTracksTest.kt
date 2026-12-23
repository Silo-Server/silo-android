package org.siloserver.silo.android.ui.screens.player

import org.siloserver.silo.common.player.MountedSubtitleTrack
import org.siloserver.silo.common.player.resolveMountedSubtitle
import org.siloserver.silo.model.download.OfflineSubtitleFile
import org.siloserver.silo.model.playback.SubtitleIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class OfflinePlaybackTracksTest {

    private val files = listOf(
        OfflineSubtitleFile(path = "/data/app/subs/0.ass", format = "ass", language = "eng", title = "Signs & Songs"),
        OfflineSubtitleFile(path = "/data/app/subs/1.sup", format = "pgs", language = "eng", forced = true),
        OfflineSubtitleFile(path = "/data/app/subs/2.srt", format = "srt", language = "fre", hearingImpaired = true),
    )

    /** A prepared MP4's timed text, the two merged sidecars, and a bitmap track the menu drops. */
    private val mediaTracks = listOf(
        textTrack(0, "0:3", null, "eng", "application/x-quicktime-tx3g"),
        textTrack(1, "0:4", null, "spa", "application/x-quicktime-tx3g"),
        textTrack(2, "1:silo-subtitle:0", "English", "eng", "text/x-ssa"),
        textTrack(3, "2:silo-subtitle:1", "English", "eng", "application/pgs", forced = true),
        textTrack(4, "0:5", null, "ger", "application/vobsub"),
    )

    @Test
    fun offlineLocalRowsNeverBecomeServerSubtitleIndexes() {
        val rows = offlineSidecarSubtitleRows(files) { true } + localEmbeddedSubtitleRows(mediaTracks)

        // Cast and replans send this index to the server; a local menu position
        // names no server subtitle, so the server applies preferences instead.
        rows.indices.forEach { ordinal -> assertNull(selectedServerSubtitleTrackIndex(ordinal, rows)) }
        assertEquals(-1, selectedServerSubtitleTrackIndex(-1, rows))
    }

    @Test
    fun sidecarSelectionResolvesToItsMergedMedia3Track() {
        val rows = offlineSidecarSubtitleRows(files) { true }

        val identity = assertIs<SubtitleIdentity.ServerSidecar>(mobileSubtitleIdentity(rows[1]))
        assertEquals(1, identity.serverIndex)
        val match = assertNotNull(resolveMountedSubtitle(identity, mediaTracks))
        assertEquals("2:silo-subtitle:1", match.track.trackId)
    }

    private fun textTrack(
        index: Int,
        trackId: String,
        label: String?,
        language: String,
        codec: String,
        forced: Boolean = false,
    ) = MountedSubtitleTrack(index, trackId, label, language, codec, forced, hearingImpaired = false)
}
