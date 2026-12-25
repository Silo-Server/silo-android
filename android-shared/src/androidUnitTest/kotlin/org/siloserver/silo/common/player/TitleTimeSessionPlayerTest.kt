package org.siloserver.silo.common.player

import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.test.utils.StubPlayer
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.model.settings.SeekIntervalState
import kotlin.test.Test
import kotlin.test.assertEquals

/** What Android's own controls see of a stream that starts part way into its title. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
class TitleTimeSessionPlayerTest {
    @Test
    fun aStreamThatStartsAtMinute40IsReportedAndSoughtInTheTitlesTime() {
        val seeks = mutableListOf<Double>()
        val player = SeekIntervalForwardingPlayer(StreamFromMinute40(), videoSeek = { seeks += it; true }) { SeekIntervalState() }

        assertEquals(2_420_000L, player.currentPosition)
        assertEquals(7_200_000L, player.duration)
        player.seekTo(600_000L)
        assertEquals(listOf(600.0), seeks)
    }

    /** 20 seconds into its stream. */
    private class StreamFromMinute40 : ForwardingPlayer(StubPlayer()) {
        private val item = MediaItem.Builder()
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MOVIE)
                    .setDurationMs(7_200_000L)
                    .setExtras(timelineOffsetExtras(2_400_000L))
                    .build(),
            )
            .build()

        override fun getCurrentMediaItem(): MediaItem = item
        override fun isCurrentMediaItemDynamic(): Boolean = false
        override fun getCurrentPosition(): Long = 20_000L
        override fun getDuration(): Long = 4_800_000L
    }
}
