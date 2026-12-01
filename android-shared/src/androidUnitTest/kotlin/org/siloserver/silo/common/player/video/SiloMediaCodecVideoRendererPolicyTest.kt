package org.siloserver.silo.common.player.video

import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.Clock
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.mediacodec.DefaultMediaCodecAdapterFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.video.VideoRendererEventListener
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.siloserver.silo.common.player.DolbyVisionTransformMode
import org.siloserver.silo.common.player.SiloMediaTransformTag
import org.siloserver.silo.model.playback.CLIENT_DV8_BASE_LAYER_FALLBACK_V1_CLAIM
import org.siloserver.silo.model.playback.CLIENT_DV8_HDR10_PLUS_SANITIZER
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class SiloMediaCodecVideoRendererPolicyTest {

    @Test
    fun resolveSiloMediaTransformTagFindsExactPeriodInMultiWindowTimeline() {
        val tagA = SiloMediaTransformTag(
            dolbyVisionMode = DolbyVisionTransformMode.DISABLED,
            mountInstanceId = 11L,
            mountToken = 1L,
            runtimeCorrections = setOf(CLIENT_DV8_HDR10_PLUS_SANITIZER),
        )
        val tagB = SiloMediaTransformTag(
            dolbyVisionMode = DolbyVisionTransformMode.DISABLED,
            mountInstanceId = 12L,
            mountToken = 2L,
            dolbyVisionBaseLayerRoute = true,
            runtimeCorrections = setOf(CLIENT_DV8_BASE_LAYER_FALLBACK_V1_CLAIM),
        )
        val timeline = multiWindowTimeline(
            "period-a" to mediaItemWithTag("https://example.test/a.mkv", tagA),
            "period-b" to mediaItemWithTag("https://example.test/b.mkv", tagB),
            "period-untagged" to MediaItem.fromUri("https://example.test/c.mkv"),
        )

        val foundA = assertIs<TransformTagLookup.Found>(
            resolveSiloMediaTransformTag(timeline, "period-a"),
        )
        assertEquals(tagA, foundA.tag)

        val foundB = assertIs<TransformTagLookup.Found>(
            resolveSiloMediaTransformTag(timeline, "period-b"),
        )
        assertEquals(tagB, foundB.tag)

        val foundUntagged = assertIs<TransformTagLookup.Found>(
            resolveSiloMediaTransformTag(timeline, "period-untagged"),
        )
        assertNull(foundUntagged.tag)

        assertEquals(
            TransformTagLookup.PeriodMissing,
            resolveSiloMediaTransformTag(timeline, "period-gone"),
        )
    }

    @Test
    fun codecReusePolicyVetoesBothEnteringAndLeavingDolbyVisionBaseLayerRoute() {
        // Entering base-layer route from native DV decoder: must discard and reselect HEVC.
        assertTrue(
            shouldVetoCodecReuseForDolbyVisionBaseLayerRoute(
                codecMimeType = MimeTypes.VIDEO_DOLBY_VISION,
                codecHardwareAccelerated = true,
                newFormatIsDolbyVisionProfile8 = true,
                baseLayerRouteActive = true,
                codecOpenedForBaseLayerRoute = false,
            ),
        )
        // Entering base-layer route from software HEVC decoder: must discard.
        assertTrue(
            shouldVetoCodecReuseForDolbyVisionBaseLayerRoute(
                codecMimeType = MimeTypes.VIDEO_H265,
                codecHardwareAccelerated = false,
                newFormatIsDolbyVisionProfile8 = true,
                baseLayerRouteActive = true,
                codecOpenedForBaseLayerRoute = false,
            ),
        )
        // Staying on base-layer route with hardware HEVC decoder: reuse allowed.
        assertFalse(
            shouldVetoCodecReuseForDolbyVisionBaseLayerRoute(
                codecMimeType = MimeTypes.VIDEO_H265,
                codecHardwareAccelerated = true,
                newFormatIsDolbyVisionProfile8 = true,
                baseLayerRouteActive = true,
                codecOpenedForBaseLayerRoute = true,
            ),
        )
        // Leaving base-layer route to native DV8 mount: must NOT keep forced HEVC decoder.
        assertTrue(
            shouldVetoCodecReuseForDolbyVisionBaseLayerRoute(
                codecMimeType = MimeTypes.VIDEO_H265,
                codecHardwareAccelerated = true,
                newFormatIsDolbyVisionProfile8 = true,
                baseLayerRouteActive = false,
                codecOpenedForBaseLayerRoute = true,
            ),
        )
        // Non-DV8 formats are unaffected by the DV8 base-layer reuse veto.
        assertFalse(
            shouldVetoCodecReuseForDolbyVisionBaseLayerRoute(
                codecMimeType = MimeTypes.VIDEO_H265,
                codecHardwareAccelerated = true,
                newFormatIsDolbyVisionProfile8 = false,
                baseLayerRouteActive = false,
                codecOpenedForBaseLayerRoute = true,
            ),
        )
    }

    @Test
    fun rendererPreservesActiveMountAcrossReplacementTimelineUntilStreamChanges() {
        val observedMounts = mutableListOf<Long?>()
        val appContext = RuntimeEnvironment.getApplication()
        val renderer = SiloMediaCodecVideoRenderer(
            context = appContext,
            codecAdapterFactory = DefaultMediaCodecAdapterFactory(appContext),
            mediaCodecSelector = MediaCodecSelector.DEFAULT,
            allowedJoiningTimeMs = 5_000L,
            enableDecoderFallback = true,
            eventHandler = Handler(Looper.getMainLooper()),
            eventListener = object : VideoRendererEventListener {},
            onActiveMountChanged = { observedMounts += it },
        )
        renderer.init(/* index = */ 0, PlayerId.UNSET, Clock.DEFAULT)

        val mount1 = SiloMediaTransformTag(
            dolbyVisionMode = DolbyVisionTransformMode.DISABLED,
            mountInstanceId = 101L,
            mountToken = 1L,
            dolbyVisionBaseLayerRoute = true,
            runtimeCorrections = setOf(CLIENT_DV8_BASE_LAYER_FALLBACK_V1_CLAIM),
        )
        val mount2 = SiloMediaTransformTag(
            dolbyVisionMode = DolbyVisionTransformMode.DISABLED,
            mountInstanceId = 102L,
            mountToken = 1L, // Same mountToken (e.g. subtitle refresh), distinct mountInstanceId.
            runtimeCorrections = setOf(CLIENT_DV8_HDR10_PLUS_SANITIZER),
        )
        val timeline1 = multiWindowTimeline(
            "period-1" to mediaItemWithTag("https://example.test/1.mkv", mount1),
        )
        val timeline2 = multiWindowTimeline(
            "period-2" to mediaItemWithTag("https://example.test/2.mkv", mount2),
        )
        val dv8Format = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
            .setCodecs("dvhe.08.06")
            .build()
        val emptyStream = NoOpSampleStream()

        renderer.setTimeline(timeline1)
        renderer.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(dv8Format),
            emptyStream,
            /* positionUs = */ 0L,
            /* joining = */ false,
            /* mayRenderStartOfStream = */ true,
            /* startPositionUs = */ 0L,
            /* offsetUs = */ 0L,
            MediaSource.MediaPeriodId("period-1"),
        )
        assertEquals(listOf<Long?>(101L), observedMounts)

        // Replacement timeline arrives before replaceStream switches off period-1:
        // period-1 is missing from timeline2, so mount 101 must NOT be cleared prematurely.
        renderer.setTimeline(timeline2)
        assertEquals(listOf<Long?>(101L), observedMounts)

        // Once replaceStream hands over period-2, the active mount updates to 102.
        renderer.replaceStream(
            arrayOf(dv8Format),
            emptyStream,
            /* startPositionUs = */ 0L,
            /* offsetUs = */ 0L,
            MediaSource.MediaPeriodId("period-2"),
        )
        assertEquals(listOf<Long?>(101L, 102L), observedMounts)

        // Disabling clears the active mount.
        renderer.disable()
        assertEquals(listOf<Long?>(101L, 102L, null), observedMounts)

        renderer.reset()
        assertEquals(listOf<Long?>(101L, 102L, null, null), observedMounts)
    }

    private fun mediaItemWithTag(uri: String, tag: SiloMediaTransformTag): MediaItem =
        MediaItem.Builder()
            .setUri(uri)
            .setTag(tag)
            .build()

    private fun multiWindowTimeline(vararg entries: Pair<Any, MediaItem>): Timeline =
        object : Timeline() {
            override fun getWindowCount(): Int = entries.size
            override fun getPeriodCount(): Int = entries.size

            override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window =
                window.set(
                    /* uid = */ entries[windowIndex].first,
                    /* mediaItem = */ entries[windowIndex].second,
                    /* manifest = */ null,
                    /* presentationStartTimeMs = */ C.TIME_UNSET,
                    /* windowStartTimeMs = */ C.TIME_UNSET,
                    /* elapsedRealtimeEpochOffsetMs = */ C.TIME_UNSET,
                    /* isSeekable = */ true,
                    /* isDynamic = */ false,
                    /* liveConfiguration = */ null,
                    /* defaultPositionUs = */ 0L,
                    /* durationUs = */ 60_000_000L,
                    /* firstPeriodIndex = */ windowIndex,
                    /* lastPeriodIndex = */ windowIndex,
                    /* positionInFirstPeriodUs = */ 0L,
                )

            override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period =
                period.set(
                    /* id = */ if (setIds) entries[periodIndex].first else null,
                    /* uid = */ if (setIds) entries[periodIndex].first else null,
                    /* windowIndex = */ periodIndex,
                    /* durationUs = */ 60_000_000L,
                    /* positionInWindowUs = */ 0L,
                    /* adPlaybackState = */ androidx.media3.common.AdPlaybackState.NONE,
                    /* isPlaceholder = */ false,
                )

            override fun getIndexOfPeriod(uid: Any): Int =
                entries.indexOfFirst { it.first == uid }

            override fun getUidOfPeriod(periodIndex: Int): Any = entries[periodIndex].first
        }

    private class NoOpSampleStream : SampleStream {
        override fun isReady(): Boolean = false
        override fun maybeThrowError() = Unit
        override fun readData(
            formatHolder: FormatHolder,
            buffer: DecoderInputBuffer,
            readFlags: Int,
        ): Int = C.RESULT_NOTHING_READ

        override fun skipData(positionUs: Long): Int = 0
    }
}
