package org.siloserver.silo.common.player.video

import org.siloserver.silo.model.catalog.FileVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
    fun aChannelLeavesTheVersionFreeAndALibraryPlayHasNoChannelPosition() {
        assertNull(request(ChannelPlaybackContext(4217) { 1.0 }).allowAlternateVersions())
        assertNull(request(null).allowAlternateVersions())
        assertNull(request(null, resume = 12.0).channelStartPosition())
    }

    private fun version(id: Int, length: Double, resolution: String = "1080p") =
        FileVersion(fileId = id, duration = length, resolution = resolution)

    @Test
    fun theChannelsPositionMovesWithTheVersionThatPlays() {
        var scheduled = 600.0
        val channel = ChannelPlaybackContext(1) { scheduled }
        val versions = listOf(version(1, 3000.0), version(2, 3003.0), version(3, 3300.0), version(4, 2100.0))
        assertEquals(1, channel.choose(versions, emptyList(), null)?.fileId)
        assertEquals(600.0, channel.livePositionSeconds())

        // The server plays a longer one: it joins further in, so that it ends with the slot.
        assertEquals(850.0, channel.placeIn(3, 550.0))
        channel.play(3)
        assertEquals(900.0, channel.livePositionSeconds())
        assertEquals(550.0, channel.onSchedule(850.0))
        // Going back undoes it.
        channel.play(1)
        assertEquals(600.0, channel.livePositionSeconds())
        // One that isn't due for another five minutes starts at once, and stays that far ahead.
        channel.play(4)
        assertEquals(0.0, channel.livePositionSeconds())
        scheduled = 660.0
        assertEquals(60.0, channel.livePositionSeconds())
        // A file the title doesn't list has no known length to go by.
        channel.play(99)
        assertEquals(60.0, channel.livePositionSeconds())
    }

    @Test
    fun aChosenVersionThatIsGoneGivesWayToTheScheduledFileOnce() {
        val channel = ChannelPlaybackContext(1) { 600.0 }
        val versions = listOf(version(1, 3000.0, "2160p"), version(2, 3004.0))
        assertEquals(2, channel.choose(versions, emptyList(), "1080p")?.fileId)
        assertEquals(604.0, channel.livePositionSeconds())

        assertTrue(channel.fallBackToSchedule())
        assertEquals(1, channel.choose(versions, emptyList(), "1080p")?.fileId)
        assertEquals(600.0, channel.livePositionSeconds())
        assertFalse(channel.fallBackToSchedule())
        assertNull(ChannelPlaybackContext(7) { 0.0 }.choose(versions, emptyList(), null))
    }

    @Test
    fun aRenewalOnAnotherVersionKeepsTheViewersMomentOfTheProgram() {
        val scheduled = version(1, 3000.0)
        fun playingLonger() = ChannelPlaybackContext(1) { 600.0 }.also {
            it.choose(listOf(scheduled, version(3, 3300.0)), emptyList(), null)
            it.play(3)
        }

        // At 800 of a version that is at 900: 100 seconds behind the channel, so at 500 of the scheduled file.
        val delisted = playingLonger()
        val renewal = request(delisted, resume = 800.0)
        val resume = renewal.channelResume()
        assertEquals(800.0, renewal.channelStartPosition(resume))
        assertEquals(1, delisted.choose(listOf(scheduled), emptyList(), null)?.fileId)
        assertEquals(500.0, renewal.channelStartPosition(resume))

        // Still listed, but gone from disk.
        val missing = playingLonger()
        val refused = request(missing, resume = 800.0)
        val before = refused.channelResume()
        assertTrue(missing.fallBackToSchedule())
        assertEquals(500.0, refused.onScheduledFile(before).channelStartPosition())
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
