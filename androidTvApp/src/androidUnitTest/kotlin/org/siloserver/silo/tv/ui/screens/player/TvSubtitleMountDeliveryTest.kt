package org.siloserver.silo.tv.ui.screens.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.player.subtitleArtifactTrackId
import org.siloserver.silo.model.playback.SubtitleIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TvSubtitleMountDeliveryTest {

    @Test
    fun `same-generation reopen on a new transport mount nonce rejects earlier dispatch`() = runTest {
        val queue = TvSubtitleMountQueue()
        val owner = TvSubtitleRemountOwner(
            identity = SubtitleIdentity.ServerSidecar(serverIndex = 3),
            generation = 5L,
        )

        val beforeReopen = queue.enqueue(owner, trackIndex = 2, transportMountNonce = 10L)
        // reopenSameRoute allocates a new mount nonce and re-arms the same adapter generation.
        queue.invalidate()
        val afterReopen = queue.enqueue(owner, trackIndex = 0, transportMountNonce = 11L)

        assertFalse(queue.isCurrent(beforeReopen, currentTransportMountNonce = 10L))
        assertFalse(queue.isCurrent(beforeReopen, currentTransportMountNonce = 11L))
        assertTrue(queue.isCurrent(afterReopen, currentTransportMountNonce = 11L))

        val collected = mutableListOf<TvSubtitleMountRequest>()
        val job = launch { queue.requests.collect { collected += it } }
        runCurrent()
        assertEquals(listOf(afterReopen), collected)
        job.cancel()
    }

    @Test
    fun `backend remount rearms resolved owner and resolves identity against new track order`() {
        val latch = SubtitleRemountReselection()
        val identity = SubtitleIdentity.ServerSidecar(serverIndex = 4)
        latch.arm(identity = identity, generation = 9L)

        val firstMountTracks = listOf(
            PlayerTrackEntry(index = 0, label = "Japanese", language = "ja", trackId = "1", isSelected = false),
            PlayerTrackEntry(
                index = 1,
                label = "English",
                language = "en",
                trackId = subtitleArtifactTrackId(4),
                isSelected = false,
            ),
        )
        val firstEvent = assertIs<TvSubtitleRemountEvent.Select>(
            latch.consume(
                subtitleTracks = firstMountTracks,
                snapshotKey = "m1",
                settled = false,
                transportMounted = true,
            ),
        )
        assertEquals(1, firstEvent.trackIndex)
        assertTrue(latch.ownsResolved(9L))

        // Backend swap calls backend.mount(): rearm so the old ordinal is not replayed.
        assertTrue(latch.rearmResolved())
        assertFalse(latch.ownsResolved(9L))
        assertEquals(identity, latch.pendingIdentity)

        // New mount publishes the same artifact at ordinal 0 instead of 1.
        val remountedTracks = listOf(
            PlayerTrackEntry(
                index = 0,
                label = "English",
                language = "en",
                trackId = subtitleArtifactTrackId(4),
                isSelected = false,
            ),
            PlayerTrackEntry(index = 1, label = "Japanese", language = "ja", trackId = "1", isSelected = false),
        )
        val secondEvent = assertIs<TvSubtitleRemountEvent.Select>(
            latch.consume(
                subtitleTracks = remountedTracks,
                snapshotKey = "m2",
                settled = false,
                transportMounted = true,
            ),
        )
        assertEquals(0, secondEvent.trackIndex)
        assertEquals(0, resolveTvMountedSubtitleTrackIndex(identity, remountedTracks, emptyList()))
    }
}
