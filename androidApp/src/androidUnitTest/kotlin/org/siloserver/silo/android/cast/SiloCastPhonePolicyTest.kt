package org.siloserver.silo.android.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.siloserver.silo.cast.SiloCastCloseReason
import org.siloserver.silo.cast.SiloCastLaunchRequest
import org.siloserver.silo.cast.SiloCastNowPlayingSummary
import org.siloserver.silo.cast.SiloCastPlaybackState
import org.siloserver.silo.cast.SiloCastPlaybackRequest
import org.siloserver.silo.common.cast.SiloCastTarget

/** The phone's rules for a TV that keeps several controllers (silo-apple SiloControlPhonePolicy). */
class SiloCastPhonePolicyTest {
    private val target = SiloCastTarget(deviceId = "tv-1", name = "Living Room", host = "10.0.0.2", port = 4711, version = 2)
    /** The catalog's English wording (cast.replace.*), as the app's resources give it. */
    private object EnglishText : SiloCastReplaceText {
        override val replace = "Replace"
        override fun resolve(text: SiloCastText) = (text as SiloCastText.Verbatim).text
        override fun playOn(tv: String) = "Play on $tv"
        override fun tvIsPlaying(tv: String, title: String) = "$tv is playing $title. Playing this will stop it."
        override fun someoneWatchingSomething(tv: String) = "Someone is watching something on $tv. Play yours instead?"
        override fun someoneWatching(title: String, tv: String) = "Someone is watching $title on $tv. Play yours instead?"
        override fun profileWatching(profile: String, title: String, tv: String) =
            "$profile is watching $title on $tv. Play yours instead?"
    }

    private val request = SiloCastLaunchRequest(
        serverId = "srv-1",
        playback = SiloCastPlaybackRequest(contentId = "miasma", startFromBeginning = true),
    )

    @Test
    fun anOlderTvsCloseAlwaysForgetsIt() {
        for (reason in listOf(null, SiloCastCloseReason.Timeout, SiloCastCloseReason.Replaced)) {
            assertEquals(
                SiloCastCloseResponse.LetGo(forgetTarget = true),
                SiloCastClosePolicy.response(reason, tvKeepsOtherControllers = false),
            )
        }
    }

    @Test
    fun aMultiControllerTvSaysWhetherToReconnectOrForget() {
        fun response(reason: String?) = SiloCastClosePolicy.response(reason, tvKeepsOtherControllers = true)
        assertEquals(SiloCastCloseResponse.Reconnect, response(SiloCastCloseReason.Timeout))
        assertEquals(SiloCastCloseResponse.LetGo(forgetTarget = true), response(SiloCastCloseReason.TvDisconnected))
        assertEquals(SiloCastCloseResponse.LetGo(forgetTarget = true), response(null))
        for (reason in listOf(
            SiloCastCloseReason.TooManyControllers,
            SiloCastCloseReason.Unauthorized,
            SiloCastCloseReason.LaunchTimeout,
            SiloCastCloseReason.Replaced,
        )) {
            assertEquals(reason, SiloCastCloseResponse.LetGo(forgetTarget = false), response(reason))
        }
    }

    @Test
    fun theTvsPromptNamesWhoIsWatchingAndTiesConsentToThatTitle() {
        val pending = SiloCastReplacePrompt.fromTv(
            target,
            request,
            SiloCastNowPlayingSummary(contentId = "oak", title = "Oak Street", subtitle = "Season 1", profileName = "Alex"),
            fallbackMessage = SiloCastText.Verbatim("Alex is watching Oak Street on this TV."),
        )
        assertEquals("Alex is watching Season 1 · Oak Street on Living Room. Play yours instead?", pending.message(EnglishText))
        assertEquals("Replace", pending.confirmLabel(EnglishText))
        assertEquals(SiloCastReplaceConsent(contentId = "oak"), pending.consent)
        assertEquals(request, pending.request)
    }

    @Test
    fun aPromptWithoutAProfileNameOrSummaryStillReads() {
        assertEquals(
            "Someone is watching Oak Street on Living Room. Play yours instead?",
            SiloCastReplacePrompt.tvMessage(SiloCastNowPlayingSummary(title = "Oak Street"), "Living Room", null, EnglishText),
        )
        val fallback = SiloCastReplacePrompt.fromTv(target, request, nowPlaying = null, fallbackMessage = SiloCastText.Verbatim("Taken."))
        assertEquals("Taken.", fallback.message(EnglishText))
        assertNull(fallback.consent.contentId)
    }

    @Test
    fun thePhoneAsksBeforeReplacingADifferentTitleOnly() {
        assertTrue(SiloCastReplacePrompt.replacesPlayingTitle("oak", "miasma"))
        assertFalse(SiloCastReplacePrompt.replacesPlayingTitle("oak", "oak"))
        assertFalse(SiloCastReplacePrompt.replacesPlayingTitle(null, "miasma"))
        assertFalse(SiloCastReplacePrompt.replacesPlayingTitle("", "miasma"))

        val pending = SiloCastReplacePrompt.beforeSending(target, request, currentContentId = "oak", currentTitle = "Oak Street")
        assertEquals("Living Room is playing Oak Street. Playing this will stop it.", pending.message(EnglishText))
        assertEquals("Play on Living Room", pending.confirmLabel(EnglishText))
        assertEquals(SiloCastReplaceConsent(contentId = "oak"), pending.consent)
    }

    @Test
    fun resumeTokensBelongToOneTvServerAndProfile() {
        val tokens = SiloCastResumeTokens { lhs, rhs -> lhs == rhs }
        tokens.store("tok-1", tvId = "tv-1", serverId = "srv-1", profileId = "alex")
        assertEquals("tok-1", tokens.token("tv-1", "srv-1", "alex"))
        assertNull(tokens.token("tv-2", "srv-1", "alex"))
        assertNull(tokens.token("tv-1", "srv-2", "alex"))
        assertNull(tokens.token("tv-1", "srv-1", "sam"))

        // A ready without a token (older TV, or a reused identity) keeps the last one.
        tokens.store(null, tvId = "tv-1", serverId = "srv-1", profileId = "alex")
        tokens.store("", tvId = "tv-1", serverId = "srv-1", profileId = "alex")
        assertEquals("tok-1", tokens.token("tv-1", "srv-1", "alex"))
    }

    private val ready = SiloCastPlaybackState(
        contentId = "previous", sessionId = "one", title = "Previous",
        isPlaying = false, isLoading = false, isBuffering = false, currentTime = 0.0, duration = 100.0,
        audioTracks = emptyList(), subtitleTracks = emptyList(), qualityOptions = emptyList(),
        activeQualityId = "auto", isQualitySwitching = false, playbackSpeed = 1.0, videoGravity = "fit",
        hdrEnabled = false, supportsVideoGravity = false, supportsHDRToggle = false,
        volume = 1.0, isMuted = false, hasNextEpisode = true,
    )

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
    fun retryIgnoresAnEchoOfTheOutgoingFailure() {
        val failed = ready.copy(error = "Failed")
        val retry = SiloCastPendingLaunch(
            "previous", isSent = true, replacingContentId = "previous",
            replacingSessionId = failed.sessionId, replacingError = failed.error,
        )
        for (launch in listOf(retry, retry.copy(contentId = "", isNextEpisode = true))) {
            assertEquals(launch, launch.reconcile(failed))
            assertNull(launch.reconcile(failed.copy(error = "New failure")))
            assertNull(launch.reconcile(failed.copy(sessionId = "new")))
        }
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
