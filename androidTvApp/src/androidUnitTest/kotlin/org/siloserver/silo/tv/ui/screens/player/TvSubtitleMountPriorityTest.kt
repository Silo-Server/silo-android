package org.siloserver.silo.tv.ui.screens.player

import org.siloserver.silo.common.player.subtitleArtifactTrackId
import org.siloserver.silo.model.playback.SubtitleIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * TV drives subtitle mounting from two pipelines at once: the subtitle
 * transaction, and the legacy restore/auto machinery that reacts to track
 * changes. They share a single remount latch, and a transaction's own replan
 * republishes the track list — so the legacy pipeline reliably fires *after*
 * the transaction and used to overwrite the selection the user just made.
 *
 * Authority, not timing, decides who owns the mount.
 */
class TvSubtitleMountPriorityTest {

    private fun track(index: Int, trackId: String?) = PlayerTrackEntry(
        index = index,
        label = "English",
        language = "en",
        isSelected = false,
        codecOrMime = "subrip",
        isForced = false,
        trackId = trackId,
    )

    @Test
    fun `a rollback-armed Off cannot evict a pick between its match and its ack`() {
        // The device sequence: the user's sidecar matched at 09.038, a rollback
        // armed Off at 09.057, the sidecar mounted at 09.113 — and at 09.735 the
        // Off fired and switched it off. The latch was unowned between match and
        // acknowledgement, so the lower-authority Off walked straight in.
        val latch = SubtitleRemountReselection()
        val chosen = SubtitleIdentity.ServerSidecar(serverIndex = 0)
        latch.arm(chosen, generation = 1, priority = TvSubtitleMountPriority.UserTransaction)

        val matched = assertIs<TvSubtitleRemountEvent.Select>(
            latch.consume(
                listOf(track(20, "1:" + subtitleArtifactTrackId(0))),
                snapshotKey = "tracks",
                settled = true,
            ),
        )
        assertEquals(20, matched.trackIndex)

        // Rollback arms the predecessor identity while the mount is in flight.
        assertFalse(
            latch.arm(SubtitleIdentity.Off, generation = 3, priority = TvSubtitleMountPriority.Restore),
            "the resolved pick must keep defending its mount until acknowledged",
        )
        assertNull(
            latch.consume(emptyList(), snapshotKey = null, settled = true),
            "the rejected Off must not produce a disable",
        )

        // Once acknowledged, ordinary restores work again.
        latch.acknowledgeResolved(generation = 1)
        assertTrue(latch.arm(SubtitleIdentity.Off, generation = 4, priority = TvSubtitleMountPriority.Restore))
    }

    @Test
    fun `the same sidecar merged twice still resolves`() {
        // Observed on device: Media3 reported the one sidecar under two merge
        // child indices, "1:silo-subtitle:3" and "2:silo-subtitle:3". Both
        // denote the same authored artifact, so refusing them as ambiguous left
        // the mount unresolved until the deadline blew and the whole
        // transaction rolled back to Off.
        val latch = SubtitleRemountReselection()
        latch.arm(
            SubtitleIdentity.ServerSidecar(serverIndex = 3),
            generation = 1,
            priority = TvSubtitleMountPriority.UserTransaction,
        )

        val event = assertIs<TvSubtitleRemountEvent.Select>(
            latch.consume(
                listOf(
                    track(11, "1:" + subtitleArtifactTrackId(3)),
                    track(12, "2:" + subtitleArtifactTrackId(3)),
                ),
                snapshotKey = "duplicated",
                settled = true,
            ),
        )
        assertEquals(11, event.trackIndex, "resolve deterministically to the first merge")
    }
}
