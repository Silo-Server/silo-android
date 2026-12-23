package org.siloserver.silo.common.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.StuckPlayerException
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.StubExoPlayer
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
class FailedRendererTrackTypeTest {

    private fun rendererError(mime: String): ExoPlaybackException =
        ExoPlaybackException.createForRenderer(
            RuntimeException("decode failed"),
            "renderer",
            0,
            Format.Builder().setSampleMimeType(mime).build(),
            C.FORMAT_HANDLED,
            false,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
        )

    /**
     * What MediaSession delivers to the controller. The session bundles the
     * error and the controller rebuilds a base exception from it, so the
     * renderer attribution does not survive the crossing.
     */
    private fun controllerCopy(source: PlaybackException): PlaybackException =
        PlaybackException.fromBundle(source.toBundle())

    private fun serviceWithError(error: ExoPlaybackException): ExoPlayer = object : StubExoPlayer() {
        override fun getPlayerError(): ExoPlaybackException = error
    }

    @Test
    fun controllerCopyRecoversTheTrackTypeFromTheServicePlayer() {
        val typed = rendererError(MimeTypes.VIDEO_DOLBY_VISION)
        val delivered = controllerCopy(typed)

        assertNull(delivered.failedRendererTrackType(), "the controller-side copy carries no renderer attribution")
        assertEquals(
            C.TRACK_TYPE_VIDEO,
            delivered.failedRendererTrackType(serviceWithError(typed)),
            "the in-process player still holds the typed exception for the same failure",
        )
    }

    @Test
    fun stuckPlayerExceptionsClassifyByStuckTypeEvenAcrossBundledControllerCopy() {
        val stuckPlaying = ExoPlaybackException.createForUnexpected(
            StuckPlayerException(StuckPlayerException.STUCK_PLAYING_NO_PROGRESS, 10_000),
            PlaybackException.ERROR_CODE_TIMEOUT,
        )
        assertEquals(
            DolbyVisionTransformQuarantine.STUCK_PLAYBACK_CLASSIFICATION,
            stuckPlaying.failureClassification(),
        )
        assertEquals(
            DolbyVisionTransformQuarantine.STUCK_PLAYBACK_CLASSIFICATION,
            controllerCopy(stuckPlaying).failureClassification(serviceWithError(stuckPlaying)),
        )

        val stuckBufferingNoProgress = ExoPlaybackException.createForUnexpected(
            StuckPlayerException(StuckPlayerException.STUCK_BUFFERING_NO_PROGRESS, 600_000),
            PlaybackException.ERROR_CODE_TIMEOUT,
        )
        assertEquals("transport_stall", stuckBufferingNoProgress.failureClassification())
        assertEquals(
            "transport_stall",
            controllerCopy(stuckBufferingNoProgress).failureClassification(serviceWithError(stuckBufferingNoProgress)),
        )

        val stuckBufferingNotLoading = ExoPlaybackException.createForUnexpected(
            StuckPlayerException(StuckPlayerException.STUCK_BUFFERING_NOT_LOADING, 4_000),
            PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK,
        )
        assertEquals("player_failure", stuckBufferingNotLoading.failureClassification())
        assertEquals(
            "player_failure",
            controllerCopy(stuckBufferingNotLoading).failureClassification(serviceWithError(stuckBufferingNotLoading)),
        )

        val stuckSuppressed = ExoPlaybackException.createForUnexpected(
            StuckPlayerException(StuckPlayerException.STUCK_SUPPRESSED, 600_000),
            PlaybackException.ERROR_CODE_TIMEOUT,
        )
        assertEquals("player_failure", stuckSuppressed.failureClassification())

        val stuckNotEnding = ExoPlaybackException.createForUnexpected(
            StuckPlayerException(StuckPlayerException.STUCK_PLAYING_NOT_ENDING, 10_000),
            PlaybackException.ERROR_CODE_TIMEOUT,
        )
        assertEquals("player_failure", stuckNotEnding.failureClassification())

        val nonStuckTimeout = ExoPlaybackException.createForUnexpected(
            RuntimeException("release timed out"),
            PlaybackException.ERROR_CODE_TIMEOUT,
        )
        assertEquals("player_failure", nonStuckTimeout.failureClassification())
    }
}
