package org.siloserver.silo.android.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.siloserver.silo.cast.SiloCastPlaybackState
import org.siloserver.silo.common.cast.SiloCastTarget

/** The phone's rules for a TV that keeps several controllers (silo-apple SiloControlPhonePolicy). */
class SiloCastPhonePolicyTest {
    @Test
    fun resumeTokensBelongToOneTvServerAccountAndProfile() {
        val tokens = SiloCastResumeTokens { lhs, rhs -> lhs == rhs }
        tokens.store("tok-1", tvId = "tv-1", serverId = "srv-1", accountId = "a", profileId = "alex")
        assertEquals("tok-1", tokens.token("tv-1", "srv-1", "a", "alex"))
        assertNull(tokens.token("tv-2", "srv-1", "a", "alex"))
        assertNull(tokens.token("tv-1", "srv-2", "a", "alex"))
        assertNull(tokens.token("tv-1", "srv-1", "a", "sam"))
        assertNull("another account can have a profile with the same id", tokens.token("tv-1", "srv-1", "b", "alex"))

        // A ready without a token (older TV, or a reused identity) keeps the last one.
        tokens.store(null, tvId = "tv-1", serverId = "srv-1", accountId = "a", profileId = "alex")
        tokens.store("", tvId = "tv-1", serverId = "srv-1", accountId = "a", profileId = "alex")
        assertEquals("tok-1", tokens.token("tv-1", "srv-1", "a", "alex"))
    }

    private val target = SiloCastTarget(deviceId = "tv-1", name = "Living Room", host = "10.0.0.2", port = 4711, version = 2)

    private val ready = SiloCastPlaybackState(
        contentId = "previous", sessionId = "one", title = "Previous",
        isPlaying = false, isLoading = false, isBuffering = false, currentTime = 0.0, duration = 100.0,
        audioTracks = emptyList(), subtitleTracks = emptyList(), qualityOptions = emptyList(),
        activeQualityId = "auto", isQualitySwitching = false, playbackSpeed = 1.0, videoGravity = "fit",
        hdrEnabled = false, supportsVideoGravity = false, supportsHDRToggle = false,
        volume = 1.0, isMuted = false, hasNextEpisode = true,
    )

    @Test
    fun speedAvailabilityFollowsTheCurrentTitleAndTheReceiversCapabilities() {
        val remote = SiloCastControllerState(playbackState = ready)
        assertTrue(remote.supportsPlaybackSpeed) // Older TV without a per-title capability.
        val channel = remote.copy(playbackState = ready.copy(supportsPlaybackSpeed = false))
        assertFalse(channel.supportsPlaybackSpeed)
        val library = channel.copy(playbackState = ready.copy(supportsPlaybackSpeed = true))
        assertTrue(library.supportsPlaybackSpeed)
        assertFalse(library.copy(noPlaybackSpeed = true).supportsPlaybackSpeed)
        assertFalse(library.copy(playbackState = null).supportsPlaybackSpeed)
    }

    @Test
    fun aPassiveProbeCannotBecomeThePlayDestinationBeforePlaybackIsConfirmed() {
        val pending = SiloCastControllerState(connectedTarget = target, isAutoResuming = true)
        assertFalse(pending.hasActiveSession)
        assertFalse(pending.isConnected)
        assertFalse(pending.copy(isReconnecting = true).hasActiveSession)
        val active = pending.copy(playbackState = ready, isAutoResuming = false)
        assertTrue(active.hasActiveSession)
        assertTrue(active.isConnected)
        assertTrue(active.copy(isReconnecting = true).hasActiveSession)
    }

    @Test
    fun restartRejectsStaleFramesAndCanSettlePaused() {
        val restart = SiloCastPendingLaunch("previous", isSent = true, replacingContentId = "previous", replacingSessionId = "one")
        assertEquals(restart, restart.reconcile(ready))
        val loading = requireNotNull(restart.reconcile(ready.copy(isLoading = true)))
        assertTrue(loading.sawLoading)
        assertNull(loading.reconcile(ready))
        assertNull(restart.reconcile(ready.copy(sessionId = "two")))
    }

    @Test
    fun nextEpisodeLocksOntoIncomingTitleThroughBuffering() {
        val next = SiloCastPendingLaunch("", isSent = true, replacingContentId = "previous", isNextEpisode = true)
        assertEquals(next, next.reconcile(ready))
        assertNull(next.reconcile(ready.copy(error = "Unable to start next episode")))
        val incoming = ready.copy(contentId = "incoming", title = "Incoming")
        val loading = requireNotNull(next.reconcile(incoming.copy(isBuffering = true)))
        assertEquals("incoming", loading.contentId)
        assertEquals(loading, loading.reconcile(ready))
        assertNull(loading.reconcile(incoming))
        assertNull(loading.reconcile(incoming.copy(isLoading = true, error = "Failed")))
        val unsent = next.copy(isSent = false)
        assertEquals(unsent, unsent.reconcile(incoming))
    }
}
