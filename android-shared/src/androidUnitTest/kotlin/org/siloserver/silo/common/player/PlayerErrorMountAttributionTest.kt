package org.siloserver.silo.common.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@UnstableApi
class PlayerErrorMountAttributionTest {

    @Test
    fun `tracked period error attributes to that period's mount token`() {
        val period = MediaSource.MediaPeriodId("period-1")
        val eventTime = eventTime(
            timeline = videoTimeline(mountToken = 7L),
            windowIndex = 0,
            mediaPeriodId = period,
        )
        val error = rendererError(period)

        assertEquals(
            PlayerErrorMountAttribution.Attributed(7L),
            eventTime.playerErrorMountAttribution(error),
        )
    }

    @Test
    fun `evicted period fallback to successor timeline is rejected as stale`() {
        val evictedPeriod = MediaSource.MediaPeriodId("old-period")
        // Simulates DefaultAnalyticsCollector.getEventTimeForErrorEvent falling back
        // to the successor's current timeline with mediaPeriodId = null.
        val fallbackNullPeriod = eventTime(
            timeline = videoTimeline(mountToken = 8L),
            windowIndex = 0,
            mediaPeriodId = null,
        )
        assertEquals(
            PlayerErrorMountAttribution.StaleEvictedPeriod,
            fallbackNullPeriod.playerErrorMountAttribution(rendererError(evictedPeriod)),
        )

        val successorPeriod = MediaSource.MediaPeriodId("new-period")
        val fallbackDifferentPeriod = eventTime(
            timeline = videoTimeline(mountToken = 8L),
            windowIndex = 0,
            mediaPeriodId = successorPeriod,
        )
        assertEquals(
            PlayerErrorMountAttribution.StaleEvictedPeriod,
            fallbackDifferentPeriod.playerErrorMountAttribution(rendererError(evictedPeriod)),
        )
    }

    @Test
    fun `foreign media item without video mount tag is dropped`() {
        val period = MediaSource.MediaPeriodId("audiobook-period")
        val foreignTimeline = SinglePeriodTimeline(
            /* durationUs = */ 60_000_000L,
            /* isSeekable = */ true,
            /* isDynamic = */ false,
            /* useLiveConfiguration = */ false,
            /* manifest = */ null,
            MediaItem.Builder().setUri("https://example.invalid/audiobook.m4b").build(),
        )
        val eventTime = eventTime(
            timeline = foreignTimeline,
            windowIndex = 0,
            mediaPeriodId = period,
        )

        assertEquals(
            PlayerErrorMountAttribution.ForeignMediaItem,
            eventTime.playerErrorMountAttribution(rendererError(period)),
        )
    }

    @Test
    fun `period-less error with empty timeline returns unattributed`() {
        val eventTime = eventTime(
            timeline = Timeline.EMPTY,
            windowIndex = 0,
            mediaPeriodId = null,
        )
        val error = ExoPlaybackException.createForUnexpected(
            RuntimeException("player startup failure"),
            PlaybackException.ERROR_CODE_UNSPECIFIED,
        )

        assertEquals(
            PlayerErrorMountAttribution.Unattributed,
            eventTime.playerErrorMountAttribution(error),
        )
    }

    @Test
    fun `period-less error on mounted video window attributes to that window's mount token`() {
        val eventTime = eventTime(
            timeline = videoTimeline(mountToken = 11L),
            windowIndex = 0,
            mediaPeriodId = null,
        )
        val error = ExoPlaybackException.createForUnexpected(
            RuntimeException("unexpected"),
            PlaybackException.ERROR_CODE_UNSPECIFIED,
        )

        assertEquals(
            PlayerErrorMountAttribution.Attributed(11L),
            eventTime.playerErrorMountAttribution(error),
        )
    }

    private fun videoTimeline(mountToken: Long): Timeline {
        val item = MediaItem.Builder()
            .setUri("https://example.invalid/stream/$mountToken.m3u8")
            .setTag(
                SiloMediaTransformTag(
                    dolbyVisionMode = DolbyVisionTransformMode.DISABLED,
                    mountToken = mountToken,
                ),
            )
            .build()
        return SinglePeriodTimeline(
            /* durationUs = */ 60_000_000L,
            /* isSeekable = */ true,
            /* isDynamic = */ false,
            /* useLiveConfiguration = */ false,
            /* manifest = */ null,
            item,
        )
    }

    private fun eventTime(
        timeline: Timeline,
        windowIndex: Int,
        mediaPeriodId: MediaSource.MediaPeriodId?,
    ): AnalyticsListener.EventTime = AnalyticsListener.EventTime(
        /* realtimeMs = */ 0L,
        /* timeline = */ timeline,
        /* windowIndex = */ windowIndex,
        /* mediaPeriodId = */ mediaPeriodId,
        /* eventPlaybackPositionMs = */ 0L,
        /* currentTimeline = */ timeline,
        /* currentWindowIndex = */ windowIndex,
        /* currentMediaPeriodId = */ mediaPeriodId,
        /* currentPlaybackPositionMs = */ 0L,
        /* totalBufferedDurationMs = */ 0L,
    )

    private fun rendererError(periodId: MediaSource.MediaPeriodId): ExoPlaybackException =
        ExoPlaybackException.createForRenderer(
            RuntimeException("decoder init failed"),
            "MediaCodecVideoRenderer",
            0,
            null,
            C.FORMAT_HANDLED,
            periodId,
            false,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        )
}
