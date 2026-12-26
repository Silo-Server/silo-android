package org.siloserver.silo.common.player.video

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChannelPlaybackStartTest {
    private fun request(channel: ChannelPlaybackContext?, resume: Double? = null) = VideoPlaybackStartRequest(
        contentId = "item",
        preferredFileId = 4217,
        roomId = null,
        resumePositionOverride = resume,
        channel = channel,
    )

    @Test
    fun aChannelStartsWhereTheChannelIsWhenTheRequestIsBuilt() {
        var live = 2045.0
        val start = request(ChannelPlaybackContext(4217) { live })

        assertEquals(2045.0, start.channelStartPosition())
        // Time spent reading the catalog item before the start does not put the viewer behind.
        live = 2051.5
        assertEquals(2051.5, start.channelStartPosition())
    }

    @Test
    fun aRenewalKeepsARewoundViewersPlaceButNeverPassesTheChannel() {
        val channel = ChannelPlaybackContext(4217) { 600.0 }

        // A session renewed while the viewer was ten minutes in, five behind the channel.
        assertEquals(300.0, request(channel, resume = 300.0).channelStartPosition())
        // A position ahead of the channel is pulled back to it.
        assertEquals(600.0, request(channel, resume = 900.0).channelStartPosition())
        assertEquals(600.0, request(channel, resume = Double.NaN).channelStartPosition())
    }

    @Test
    fun aChannelPinsItsFileAndALibraryPlayHasNoChannelPosition() {
        assertEquals(false, request(ChannelPlaybackContext(4217) { 1.0 }).allowAlternateVersions())
        assertNull(request(null).allowAlternateVersions())
        assertNull(request(null, resume = 12.0).channelStartPosition())
    }

    private fun stop(position: Double, duration: Double, awaitingFirstFrame: Boolean = false, hasError: Boolean = false) =
        channelStop(videoEnded = true, awaitingFirstFrame, hasError, position, duration)

    @Test
    fun aStreamThatEndsShortOfItsFileIsABrokenPlayNotTheEndOfTheProgram() {
        // The stream closed at 20:00 of a 56-minute program.
        assertEquals(ChannelStop.Broke, stop(position = 1200.0, duration = 3360.0))
        // The file's own end, to within the margin a stream may stop short by.
        assertEquals(ChannelStop.Ended, stop(position = 3352.0, duration = 3360.0))
        assertEquals(ChannelStop.Ended, stop(position = 3360.0, duration = 3360.0))
        // With no declared length the player's end is all there is to go by.
        assertEquals(ChannelStop.Ended, stop(position = 40.0, duration = 0.0))
    }

    @Test
    fun aPlayerThatNeverShowedAPictureOrAlreadyFailedSaysNothingByStopping() {
        assertEquals(ChannelStop.Ignored, stop(position = 0.0, duration = 3360.0, awaitingFirstFrame = true))
        assertEquals(ChannelStop.Ignored, stop(position = 1200.0, duration = 3360.0, hasError = true))
        // The before-end prompt of library playback, not an end at all.
        assertEquals(
            ChannelStop.Ignored,
            channelStop(videoEnded = false, awaitingFirstFrame = false, hasError = false, positionSeconds = 3355.0, durationSeconds = 3360.0),
        )
    }

    @Test
    fun onlyLibraryPlaybackMayWriteLibraryState() {
        assertEquals(true, playbackWritesLibraryState(null))
        assertEquals(false, playbackWritesLibraryState(ChannelPlaybackContext(4217) { 1.0 }))
    }

    @Test
    fun aStartFailureIsTriedAgainUnlessTheServerRefusedItForGood() {
        // A server error, an unreachable server, a 503 while the storage is away.
        assertEquals(true, channelStartFailureIsTransient(null, retryable = false, PlaybackDiagnosticsCode.START_REQUEST))
        // A refusal the server marks as worth another try.
        assertEquals(true, channelStartFailureIsTransient("source_unavailable", retryable = true, null))
        // A refusal that stands, and a title with nothing to play.
        assertEquals(false, channelStartFailureIsTransient("source_unavailable", retryable = false, null))
        assertEquals(false, channelStartFailureIsTransient(null, retryable = false, PlaybackDiagnosticsCode.NO_VERSIONS))
    }
}
