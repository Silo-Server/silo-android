package org.siloserver.silo.tv.ui.screens.player

import org.siloserver.silo.common.player.subtitleArtifactTrackId
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.playback.playbackSubtitleIdentity
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.SubtitleMediaIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubtitleRemountReselectionTest {
    @Test
    fun `ending an old adapter mount preserves a newer transport owner`() {
        for (resolved in listOf(false, true)) {
            val latch = SubtitleRemountReselection()
            val identity = SubtitleIdentity.ServerSidecar(4)
            val mounted = listOf(track(0, subtitleArtifactTrackId(4)))
            latch.arm(identity, generation = 1)
            latch.arm(identity, generation = 2)
            if (resolved) {
                assertIs<TvSubtitleRemountEvent.Select>(latch.consume(mounted, snapshotKey = "ready", settled = true))
            }
            assertFalse(latch.cancelOwned(1))
            assertTrue(latch.hasPendingOwner)
            assertTrue(latch.cancelOwned(2))
            assertFalse(latch.hasPendingOwner)
        }
    }

    @Test
    fun `native inventory identity remounts only its unique container track`() {
        val row = PlayerSubtitleInfo(
            index = 0, language = "en", codec = "mov_text", label = "English",
            source = "embedded", url = "/subtitles/0.vtt",
            serverTrackId = "file:42:subtitle:0", serverDelivery = "sidecar",
            nativeContainerTrackId = "19",
        )
        val identity = playbackSubtitleIdentity(row)
        val intended = track(index = 3, trackId = "0:19", codec = "mov_text")
        val sibling = track(index = 2, trackId = "0:23", codec = "mov_text")
        fun consume(tracks: List<PlayerTrackEntry>): TvSubtitleRemountEvent? {
            val latch = SubtitleRemountReselection()
            latch.arm(identity, generation = 1)
            return latch.consume(tracks, listOf(row), snapshotKey = "ready", settled = true)
        }
        assertEquals(3, assertIs<TvSubtitleRemountEvent.Select>(consume(listOf(sibling, intended))).trackIndex)
        assertIs<TvSubtitleRemountEvent.Failed>(consume(listOf(sibling)))
        assertIs<TvSubtitleRemountEvent.Failed>(consume(listOf(intended, intended.copy(index = 4))))
    }

    @Test
    fun `native selection waits for replacement media and an observed selected track`() {
        val gate = TvTransportMountGate()
        val latch = SubtitleRemountReselection()
        val identity = SubtitleIdentity.Embedded(
            serverIndex = 1, media = media(codec = "mov_text"), containerTrackId = "3",
        )
        val old = track(index = 0, trackId = "0:3", codec = "mov_text", selected = true)
        fun consume(tracks: List<PlayerTrackEntry>) = latch.consume(
            tracks, snapshotKey = tracks.toString(), settled = true,
            transportMounted = !gate.suppressPositionReports,
        )
        gate.expect(2)
        latch.arm(identity, generation = 2)
        assertNull(consume(listOf(old)), "The old item already contains the native track")
        assertFalse(gate.applied(1), "An older mount cannot open this boundary")
        assertNull(consume(listOf(old)))
        assertTrue(gate.applied(2))
        assertNull(consume(emptyList()))
        val replacement = old.copy(trackId = "3", isSelected = false)
        val selection = assertIs<TvSubtitleRemountEvent.Select>(consume(listOf(replacement)))
        assertEquals(0, selection.trackIndex)
        assertTrue(latch.ownsResolved(selection.owner.generation))
        assertNull(consume(listOf(replacement)), "An accepted override is not a selected track")
        val confirmation = assertIs<TvSubtitleRemountEvent.Confirmed>(
            consume(listOf(replacement.copy(isSelected = true))),
        )
        assertEquals(identity, confirmation.owner.identity)
        assertFalse(latch.hasPendingOwner)
        assertNull(consume(listOf(replacement.copy(isSelected = true))))
    }

    @Test
    fun `duplicate English forced and full PGS rows safely miss without an exact identity`() {
        val latch = SubtitleRemountReselection()
        val ambiguous = SubtitleIdentity.LocalMedia3(
            media = media(label = "English", codec = "pgs", forced = null),
        )
        latch.arm(identity = ambiguous, generation = 1)

        val event = latch.consume(
            subtitleTracks = listOf(
                track(index = 2, trackId = null, label = "English", codec = "pgs", forced = true),
                track(index = 3, trackId = null, label = "English", codec = "pgs", forced = false),
            ),
            snapshotKey = "ready",
            settled = true,
        )

        assertIs<TvSubtitleRemountEvent.Failed>(event)
    }

    @Test
    fun `merged sidecar carrying the Media3 source prefix still mounts`() {
        // Media3 reports a merged sidecar's Format.id with the MergingMediaSource
        // child index: the id authored as "silo-subtitle:0" comes back as
        // "1:silo-subtitle:0", alongside primary-stream tracks like "0:3".
        // Exact equality never matched, so the mount timed out and the whole
        // subtitle transaction rolled back to Off.
        val latch = SubtitleRemountReselection()
        latch.arm(SubtitleIdentity.ServerSidecar(serverIndex = 0), generation = 1)

        val event = assertIs<TvSubtitleRemountEvent.Select>(
            latch.consume(
                listOf(
                    track(index = 0, trackId = "0:3"),
                    track(index = 19, trackId = "0:22"),
                    track(index = 20, trackId = "1:" + subtitleArtifactTrackId(0)),
                ),
                snapshotKey = "merged",
                settled = true,
            ),
        )
        assertEquals(20, event.trackIndex)
    }

    @Test
    fun `settled empty snapshot never fails the mount before tracks publish`() {
        // A replanned server stream reports READY before it publishes its text
        // tracks. Failing here cleared the pending owner, so the tracks arrived
        // with nobody to match them and the transaction rolled back to Off --
        // subtitles silently refused to turn on.
        val latch = SubtitleRemountReselection()
        val identity = SubtitleIdentity.ServerSidecar(serverIndex = 3)
        latch.arm(identity, generation = 1)

        assertNull(latch.consume(emptyList(), snapshotKey = "ready-no-tracks", settled = true))
        assertTrue(latch.hasPendingOwner)

        val event = assertIs<TvSubtitleRemountEvent.Select>(
            latch.consume(
                listOf(track(index = 4, trackId = subtitleArtifactTrackId(3))),
                snapshotKey = "tracks-arrived",
                settled = true,
            ),
        )
        assertEquals(4, event.trackIndex)
    }

    private fun media(
        trackId: String? = null,
        label: String? = "English",
        language: String? = "en",
        codec: String? = "webvtt",
        forced: Boolean? = false,
    ): SubtitleMediaIdentity = SubtitleMediaIdentity(
        trackId = trackId,
        label = label,
        language = language,
        codecFamily = codec,
        forced = forced,
        hearingImpaired = false,
    )

    private fun track(
        index: Int,
        trackId: String?,
        label: String = "English",
        language: String? = "en",
        codec: String? = "webvtt",
        forced: Boolean = false,
        selected: Boolean = false,
    ): PlayerTrackEntry = PlayerTrackEntry(
        index = index,
        trackId = trackId,
        label = label,
        displayLabel = label,
        language = language,
        codecOrMime = codec,
        isSelected = selected,
        isForced = forced,
    )
}
