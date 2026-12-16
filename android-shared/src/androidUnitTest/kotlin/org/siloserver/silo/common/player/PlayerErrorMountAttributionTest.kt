package org.siloserver.silo.common.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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

    @Test
    fun damagedVideoOnlyStopsTheCurrentPeriodAndLeavesOtherLoadErrorsAlone() {
        val period = MediaSource.MediaPeriodId("current")
        val timeline = videoTimeline(mountToken = 7)
        val current = eventTime(timeline, 0, period)
        val failures = mutableListOf<PlaybackException>()
        val listener = object : VideoPlaybackAnalyticsListener {
            override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) {
                failures += error
            }
        }
        val dataSpec = DataSpec(android.net.Uri.parse("https://example.invalid/movie.mkv"))
        val load = LoadEventInfo(1L, dataSpec, 0L)
        fun report(event: AnalyticsListener.EventTime, cause: Throwable) {
            listener.onLoadError(event, load, MediaLoadData(C.DATA_TYPE_MEDIA), java.io.IOException(cause), true)
        }
        val damage = assertFailsWith<DolbyVisionTransformException> {
            DolbyVisionAnnexBTransformer(DolbyVisionTransformMode.PROFILE7_TO_HDR10, DolbyVisionRpuConverter { it })
                .transform(byteArrayOf(0, 0, 0, 1, 2, 1, 0, 0, 0, 1, 0, 0, 0, 1))
        }
        report(eventTime(timeline, 0, null), damage)
        report(eventTime(timeline, 0, MediaSource.MediaPeriodId("old"), period), damage)
        report(eventTime(timeline, 0, period, bufferedMs = 8_000), damage)
        report(current, java.net.SocketTimeoutException())
        report(current, DolbyVisionTransformException("dv7_rpu_conversion_failed", "conversion failed"))
        assertTrue(failures.isEmpty())
        report(current, damage)
        val failure = failures.single()
        assertTrue(failure.hasDamagedVideoSample())
        assertTrue(failure.claimDamagedVideoSample())
        assertFalse(java.io.IOException(damage).claimDamagedVideoSample())
        assertEquals(PlayerErrorMountAttribution.Attributed(7L), current.playerErrorMountAttribution(failure))
    }

    @Test
    fun onlyVideoDecodeAndContainerFailuresCountAsFailedDamageSkips() {
        fun failure(code: Int) = PlaybackException("failure", null, code)
        fun decode(mime: String) = ExoPlaybackException.createForRenderer(
            RuntimeException("decode failed"), "renderer", 0,
            androidx.media3.common.Format.Builder().setSampleMimeType(mime).build(),
            C.FORMAT_HANDLED, null, false, PlaybackException.ERROR_CODE_DECODING_FAILED,
        )
        assertTrue(decode("video/hevc").failedDamageSkip())
        assertFalse(decode("audio/aac").failedDamageSkip())
        assertTrue(failure(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED).failedDamageSkip())
        assertFalse(failure(PlaybackException.ERROR_CODE_TIMEOUT).failedDamageSkip())
        assertFalse(failure(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT).failedDamageSkip())
        assertFalse(failure(PlaybackException.ERROR_CODE_DECODING_FAILED).failedDamageSkip())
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
        currentPeriod: MediaSource.MediaPeriodId? = mediaPeriodId,
        bufferedMs: Long = 0L,
    ): AnalyticsListener.EventTime = AnalyticsListener.EventTime(
        /* realtimeMs = */ 0L,
        /* timeline = */ timeline,
        /* windowIndex = */ windowIndex,
        /* mediaPeriodId = */ mediaPeriodId,
        /* eventPlaybackPositionMs = */ 0L,
        /* currentTimeline = */ timeline,
        /* currentWindowIndex = */ windowIndex,
        /* currentMediaPeriodId = */ currentPeriod,
        /* currentPlaybackPositionMs = */ 0L,
        /* totalBufferedDurationMs = */ bufferedMs,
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
