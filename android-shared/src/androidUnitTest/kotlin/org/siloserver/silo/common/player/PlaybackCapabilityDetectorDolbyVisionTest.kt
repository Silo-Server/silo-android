package org.siloserver.silo.common.player

import android.content.Context
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import org.siloserver.silo.common.network.SiloClientBuildIdentity
import org.siloserver.silo.libass.LibassBridge
import org.siloserver.silo.model.playback.HdrCapabilities
import org.siloserver.silo.model.playback.CLIENT_DV7_TO_DV81
import org.siloserver.silo.model.playback.CLIENT_DV7_TO_HDR10
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.model.playback.DELIVERY_CLASS_HLS
import org.siloserver.silo.model.playback.DELIVERY_CLASS_ORIGINAL_HTTP
import org.siloserver.silo.model.playback.DELIVERY_CLASS_PROGRESSIVE
import org.siloserver.silo.model.playback.NATIVE_HLS_PLAYBACK_V1_FEATURE
import org.siloserver.silo.model.playback.HLS_SUBTITLE_RENDITIONS_V1_FEATURE
import org.siloserver.silo.model.playback.playbackClientFeaturesV3
import org.siloserver.silo.model.playback.CLIENT_SELECTED_AUDIO_TRACK_V1_CLAIM
import org.siloserver.silo.model.playback.CLIENT_DV10_BASE_LAYER_FALLBACK_V1_CLAIM
import org.siloserver.silo.model.playback.CLIENT_DV8_BASE_LAYER_FALLBACK_V1_CLAIM
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class PlaybackCapabilityDetectorDolbyVisionTest {

    @Test
    fun phoneAndTvScopeRouteClaimsToTheDeliveryThatHonorsThem() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = PlaybackCapabilityDetector(
            context = context,
            audioCapabilityManager = AudioCapabilityManager(context),
            libassBridge = LibassBridge(false),
            buildIdentity = SiloClientBuildIdentity(buildNumber = "test", channel = "test"),
        )

        listOf("mobile", "tv").forEach { formFactor ->
            val playbackContext = detector.detectPlaybackContext(
                formFactor = formFactor,
                appVersion = "test",
                capabilities = ClientCodecCapabilities(),
            )

            assertTrue(
                NATIVE_HLS_PLAYBACK_V1_FEATURE in playbackContext.deliveries.getValue(DELIVERY_CLASS_HLS).features,
                "$formFactor must identify its local Media3 HLS pipeline",
            )
            assertFalse(
                NATIVE_HLS_PLAYBACK_V1_FEATURE in playbackContext.deliveries.getValue(DELIVERY_CLASS_ORIGINAL_HTTP).features,
                "$formFactor must not apply the HLS sample-entry contract to original HTTP",
            )
            assertFalse(
                NATIVE_HLS_PLAYBACK_V1_FEATURE in playbackContext.deliveries.getValue(DELIVERY_CLASS_PROGRESSIVE).features,
                "$formFactor must not apply the HLS sample-entry contract to progressive delivery",
            )
            assertTrue(
                HLS_SUBTITLE_RENDITIONS_V1_FEATURE in playbackClientFeaturesV3(playbackContext),
                "$formFactor selects HLS subtitle renditions in Media3",
            )
            assertTrue(
                CLIENT_SELECTED_AUDIO_TRACK_V1_CLAIM in playbackContext.deliveries
                    .getValue(DELIVERY_CLASS_ORIGINAL_HTTP).validatedClaims,
                "$formFactor must prove source-track selection on original HTTP",
            )
            assertFalse(
                CLIENT_SELECTED_AUDIO_TRACK_V1_CLAIM in playbackContext.deliveries
                    .getValue(DELIVERY_CLASS_HLS).validatedClaims,
                "$formFactor must not leak the original-file claim into HLS",
            )
            assertFalse(
                CLIENT_SELECTED_AUDIO_TRACK_V1_CLAIM in playbackContext.deliveries
                    .getValue(DELIVERY_CLASS_PROGRESSIVE).validatedClaims,
                "$formFactor must not leak the original-file claim into progressive delivery",
            )
        }
    }

    @Test
    fun profile7ToProfile81IsAdvertisedFromHardwareDecoderAndConfirmedDolbyVisionPanel() {
        val hdr = HdrCapabilities(hdr10 = true, dolbyVisionProfiles = listOf(5, 8))
        val advertised = advertisedClientDolbyVisionTransformations(
            hdrDetails = hdr,
            nativeRpuConverterAvailable = true,
            hardwareProfile8Decoder = true,
            displayConfirmsDolbyVision = true,
        )
        assertEquals(listOf(CLIENT_DV7_TO_DV81), advertised.map { it.name })
        assertFalse(
            CLIENT_DV7_TO_HDR10 in advertised.map { it.name },
            "the HDR10 recipe needs its own decoder and route evidence; a DV panel alone is not it",
        )

        assertTrue(
            advertisedClientDolbyVisionTransformations(
                hdrDetails = hdr,
                nativeRpuConverterAvailable = true,
                hardwareProfile8Decoder = false,
                displayConfirmsDolbyVision = true,
            ).isEmpty(),
            "a software Profile 8 decoder is not a route",
        )
        assertTrue(
            advertisedClientDolbyVisionTransformations(
                hdrDetails = hdr,
                nativeRpuConverterAvailable = true,
                hardwareProfile8Decoder = true,
                displayConfirmsDolbyVision = false,
            ).isEmpty(),
            "an unknown or HDR10-only panel cannot carry Profile 8.1",
        )
        assertTrue(
            advertisedClientDolbyVisionTransformations(
                hdrDetails = hdr,
                nativeRpuConverterAvailable = false,
                hardwareProfile8Decoder = true,
                displayConfirmsDolbyVision = true,
            ).isEmpty(),
            "no packaged converter, no recipe",
        )
        assertTrue(
            advertisedClientDolbyVisionTransformations(
                hdrDetails = HdrCapabilities(hdr10 = true, dolbyVisionProfiles = listOf(5)),
                nativeRpuConverterAvailable = true,
                hardwareProfile8Decoder = true,
                displayConfirmsDolbyVision = true,
            ).isEmpty(),
            "the Dolby Vision policy can still withdraw Profile 8 from the intersection",
        )
    }

    @Test
    fun aQuarantinedTransformationIsNotAdvertisedEvenWithFullEvidence() {
        val advertised = advertisedClientDolbyVisionTransformations(
            hdrDetails = HdrCapabilities(hdr10 = true, dolbyVisionProfiles = listOf(8)),
            nativeRpuConverterAvailable = true,
            hardwareProfile8Decoder = true,
            displayConfirmsDolbyVision = true,
            hardwareHevcHdr10Decoder = true,
            hdr10TransformRouteEnabled = true,
            quarantined = setOf(CLIENT_DV7_TO_DV81),
        )

        assertEquals(listOf(CLIENT_DV7_TO_HDR10), advertised.map { it.name })
    }

    @Test
    fun tvPlaybackContextAdvertisesProfile7ToHdr10OnlyWithHardwareHevcMain10AndHdr10Output() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = PlaybackCapabilityDetector(
            context = context,
            audioCapabilityManager = AudioCapabilityManager(context),
            libassBridge = LibassBridge(false),
            buildIdentity = SiloClientBuildIdentity(buildNumber = "test", channel = "test"),
        )
        val hevc10 = org.siloserver.silo.model.playback.VideoDecodeCapability(
            codec = "hevc",
            bitDepths = listOf(8, 10),
            hardware = true,
        )
        val shieldLike = ClientCodecCapabilities(
            videoDecode = listOf(hevc10),
            hdrDetails = HdrCapabilities(hdr10 = true),
        )

        fun transformationsFor(
            formFactor: String,
            caps: ClientCodecCapabilities,
            hevcHdr10Decoder: Boolean = true,
        ): List<String> =
            detector.detectPlaybackContext(
                formFactor = formFactor,
                appVersion = "test",
                capabilities = caps,
                hardwareHevcHdr10Decoder = hevcHdr10Decoder,
            )
                .deliveries.getValue(DELIVERY_CLASS_ORIGINAL_HTTP)
                .transformations
                .map { it.name }

        assertEquals(listOf(CLIENT_DV7_TO_HDR10), transformationsFor("tv", shieldLike))
        assertTrue(
            transformationsFor("mobile", shieldLike).isEmpty(),
            "the phone stays on the server strip",
        )
        assertTrue(
            transformationsFor("tv", ClientCodecCapabilities(hdrDetails = HdrCapabilities(hdr10 = true))).isEmpty(),
            "no hardware Main10 decoder, no route",
        )
        assertTrue(
            transformationsFor("tv", shieldLike, hevcHdr10Decoder = false).isEmpty(),
            "an aggregate HDR10 flag earned by an AV1 decoder does not vouch for the HEVC path",
        )
        assertTrue(
            transformationsFor("tv", ClientCodecCapabilities(videoDecode = listOf(hevc10))).isEmpty(),
            "no HDR10 in the decoder ∩ display intersection, no route",
        )
        assertTrue(
            detector.detectPlaybackContext(
                formFactor = "tv",
                appVersion = "test",
                capabilities = shieldLike,
                hardwareHevcHdr10Decoder = true,
            )
                .deliveries.getValue(DELIVERY_CLASS_HLS)
                .transformations
                .isEmpty(),
            "client transformations are scoped to original_http",
        )
    }

    @Test
    fun freshDetectorResolvesHevcHdr10EvidenceFromTheCodecProbeWhenCapabilitiesAreInjected() {
        // CodeRabbit on #289: the HEVC HDR10 flag used to default to a field
        // that only detect() populated. Every production caller injects
        // capabilities, so a detector that had never run detect() advertised
        // no Profile 7 to HDR10 route however capable the decoder was.
        val context = ApplicationProvider.getApplicationContext<Context>()
        val hevc10 = org.siloserver.silo.model.playback.VideoDecodeCapability(
            codec = "hevc",
            bitDepths = listOf(8, 10),
            hardware = true,
        )
        val shieldLike = ClientCodecCapabilities(
            videoDecode = listOf(hevc10),
            hdrDetails = HdrCapabilities(hdr10 = true),
        )

        fun freshDetector() = PlaybackCapabilityDetector(
            context = context,
            audioCapabilityManager = AudioCapabilityManager(context),
            libassBridge = LibassBridge(false),
            buildIdentity = SiloClientBuildIdentity(buildNumber = "test", channel = "test"),
        )

        fun transformationsFromProbe(): List<String> =
            freshDetector().detectPlaybackContext(
                formFactor = "tv",
                appVersion = "test",
                capabilities = shieldLike,
            )
                .deliveries.getValue(DELIVERY_CLASS_ORIGINAL_HTTP)
                .transformations
                .map { it.name }

        fun hevcDecoder(vararg profiles: Int) = MediaCodecInfoBuilder.newBuilder()
            .setName("c2.nvidia.hevc.decoder")
            .setIsHardwareAccelerated(true)
            .setIsSoftwareOnly(false)
            .setCapabilities(
                MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                    .setMediaFormat(
                        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160),
                    )
                    .setColorFormats(intArrayOf(CodecCapabilities.COLOR_FormatYUV420Flexible))
                    .setProfileLevels(
                        profiles.map { profile ->
                            CodecProfileLevel().apply {
                                this.profile = profile
                                level = CodecProfileLevel.HEVCMainTierLevel51
                            }
                        }.toTypedArray(),
                    )
                    .build(),
            )
            .build()

        try {
            ShadowMediaCodecList.reset()
            ShadowMediaCodecList.addCodec(hevcDecoder(CodecProfileLevel.HEVCProfileMain10HDR10))
            MediaCodecCapabilitiesProbe.resetCacheForTest()
            assertEquals(
                listOf(CLIENT_DV7_TO_HDR10),
                transformationsFromProbe(),
                "a detector that never ran detect() must still read the probe's HEVC HDR10 evidence",
            )

            ShadowMediaCodecList.reset()
            ShadowMediaCodecList.addCodec(hevcDecoder(CodecProfileLevel.HEVCProfileMain10))
            MediaCodecCapabilitiesProbe.resetCacheForTest()
            assertTrue(
                transformationsFromProbe().isEmpty(),
                "a Main10 decoder without an HDR10 profile does not earn the route",
            )
        } finally {
            ShadowMediaCodecList.reset()
            MediaCodecCapabilitiesProbe.resetCacheForTest()
        }
    }

    @Test
    fun baseLayerPlanNeedsAProfile8TrackAndAnOutputWithThePromisedRange() {
        assertEquals(
            Playability.Supported,
            evaluateDolbyVisionRoute(
                profile = 8,
                route = PlannedVideoRoute.DolbyVisionBaseLayer(profile = 8, baseRange = "hdr10"),
                nativeHdr = HdrCapabilities(hdr10 = true),
            ),
        )
        assertEquals(
            Playability.DvBaseLayerMetadataMismatch(profile = 5, baseRange = "hdr10", promisedProfile = 8),
            evaluateDolbyVisionRoute(
                profile = 5,
                route = PlannedVideoRoute.DolbyVisionBaseLayer(profile = 8, baseRange = "hdr10"),
                nativeHdr = HdrCapabilities(hdr10 = true),
            ),
        )
        val verdict = evaluateDolbyVisionRoute(
            profile = 8,
            route = PlannedVideoRoute.DolbyVisionBaseLayer(profile = 8, baseRange = "hlg"),
            nativeHdr = HdrCapabilities(hdr10 = true),
        )

        assertEquals(Playability.DvBaseLayerOutputMismatch(profile = 8, baseRange = "hlg"), verdict)
        assertEquals("dv8_base_layer_output_mismatch", verdict.failureClassification())
        listOf(PlannedVideoRoute.NativeDolbyVision, PlannedVideoRoute.Unspecified).forEach { route ->
            assertEquals(
                Playability.UnsupportedDvProfile(8),
                evaluateDolbyVisionRoute(profile = 8, route = route, nativeHdr = HdrCapabilities(hdr10 = true)),
                "$route must not admit Dolby Vision on an output without native DV",
            )
        }
    }

    @Test
    fun originalHttpAdvertisesBaseLayerClaimOnlyWithTenBitHardwareHevc() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = PlaybackCapabilityDetector(
            context = context,
            audioCapabilityManager = AudioCapabilityManager(context),
            libassBridge = LibassBridge(false),
            buildIdentity = SiloClientBuildIdentity(buildNumber = "test", channel = "test"),
        )
        val hevc10 = org.siloserver.silo.model.playback.VideoDecodeCapability(
            codec = "hevc",
            bitDepths = listOf(8, 10),
            hardware = true,
        )
        val withHevc = detector.detectPlaybackContext(
            formFactor = "tv",
            appVersion = "test",
            capabilities = ClientCodecCapabilities(
                videoDecode = listOf(hevc10),
                hdrDetails = HdrCapabilities(hdr10 = true),
            ),
        )
        val hevcWithoutRange = detector.detectPlaybackContext(
            formFactor = "tv",
            appVersion = "test",
            capabilities = ClientCodecCapabilities(videoDecode = listOf(hevc10)),
        )
        val without = detector.detectPlaybackContext(
            formFactor = "tv",
            appVersion = "test",
            capabilities = ClientCodecCapabilities(),
        )

        assertTrue(
            CLIENT_DV8_BASE_LAYER_FALLBACK_V1_CLAIM in withHevc.deliveries.getValue(DELIVERY_CLASS_ORIGINAL_HTTP).validatedClaims,
        )
        assertFalse(
            CLIENT_DV8_BASE_LAYER_FALLBACK_V1_CLAIM in without.deliveries.getValue(DELIVERY_CLASS_ORIGINAL_HTTP).validatedClaims,
        )
        assertFalse(
            CLIENT_DV8_BASE_LAYER_FALLBACK_V1_CLAIM in hevcWithoutRange.deliveries.getValue(DELIVERY_CLASS_ORIGINAL_HTTP).validatedClaims,
            "a Main10-only decoder with an unprobed display must not claim a route preflight would refuse",
        )
        assertFalse(
            CLIENT_DV8_BASE_LAYER_FALLBACK_V1_CLAIM in withHevc.deliveries.getValue(DELIVERY_CLASS_HLS).validatedClaims,
            "the base-layer claim is scoped to original_http",
        )
        assertTrue(
            withHevc.output.display?.hdrEvidence in setOf(
                org.siloserver.silo.model.playback.OUTPUT_HDR_EVIDENCE_EXACT,
                org.siloserver.silo.model.playback.OUTPUT_HDR_EVIDENCE_UNKNOWN,
            ),
            "the output context must carry the display evidence tier",
        )
    }

    @Test
    fun profile10ClaimNeedsATenBitHardwareAv1DecoderAndABaseRange() {
        fun decoder(codec: String, bitDepth: Int = 10, hardware: Boolean = true) =
            org.siloserver.silo.model.playback.VideoDecodeCapability(
                codec = codec,
                bitDepths = listOf(8, bitDepth),
                hardware = hardware,
            )
        // The Fire OS 11 case: AV1 and HDR10, no Dolby Vision profile 10 reported.
        val hdr10 = HdrCapabilities(hdr10 = true, dolbyVisionProfiles = listOf(4, 5, 8, 9))
        fun claims(decode: org.siloserver.silo.model.playback.VideoDecodeCapability, hdr: HdrCapabilities?) =
            canAdvertiseDv10BaseLayerFallback(
                ClientCodecCapabilities(videoDecode = listOf(decode), hdrDetails = hdr),
                display = null,
            )

        assertTrue(claims(decoder("av1"), hdr10))
        assertFalse(claims(decoder("av1", hardware = false), hdr10), "a software AV1 decoder is not a route")
        assertFalse(claims(decoder("av1", bitDepth = 8), hdr10), "the base layer is 10-bit")
        assertFalse(claims(decoder("hevc"), hdr10), "HEVC does not read an AV1 base layer")
        assertFalse(claims(decoder("av1"), null), "preflight would refuse an unknown output")

        val context = ApplicationProvider.getApplicationContext<Context>()
        val deliveries = PlaybackCapabilityDetector(
            context = context,
            audioCapabilityManager = AudioCapabilityManager(context),
            libassBridge = LibassBridge(false),
            buildIdentity = SiloClientBuildIdentity(buildNumber = "test", channel = "test"),
        ).detectPlaybackContext(
            formFactor = "tv",
            appVersion = "test",
            capabilities = ClientCodecCapabilities(videoDecode = listOf(decoder("av1")), hdrDetails = hdr10),
        ).deliveries
        val original = deliveries.getValue(DELIVERY_CLASS_ORIGINAL_HTTP).validatedClaims
        assertTrue(CLIENT_DV10_BASE_LAYER_FALLBACK_V1_CLAIM in original)
        assertFalse(CLIENT_DV8_BASE_LAYER_FALLBACK_V1_CLAIM in original, "neither claim covers the other profile")
        assertFalse(
            CLIENT_DV10_BASE_LAYER_FALLBACK_V1_CLAIM in deliveries.getValue(DELIVERY_CLASS_HLS).validatedClaims,
        )
    }

    @Test
    fun profile10PlanIsJudgedAgainstItsOwnBaseLayerRoute() {
        val route = plannedVideoRouteFor(
            decisionReason = org.siloserver.silo.model.playback.DECISION_REASON_CLIENT_DV10_BASE_LAYER,
            effectiveDynamicRange = "hdr10",
            clientTransformations = emptyList(),
        )
        assertEquals(PlannedVideoRoute.DolbyVisionBaseLayer(profile = 10, baseRange = "hdr10"), route)
        fun verdict(codecs: String, hdr: HdrCapabilities) = evaluateDolbyVisionRoute(
            profile = preflightDolbyVisionProfile(codecs, route)!!,
            route = route,
            nativeHdr = hdr,
        )

        assertEquals(Playability.Supported, verdict("dav1.10.06", HdrCapabilities(hdr10 = true)))
        assertEquals(
            "dv10_base_layer_output_mismatch",
            verdict("dav1.10.06", HdrCapabilities()).failureClassification(),
        )
        assertEquals(
            "dv10_base_layer_metadata_mismatch",
            verdict("dvhe.08.06", HdrCapabilities(hdr10 = true)).failureClassification(),
        )
        assertEquals(
            "dv10_base_layer_decoder_unavailable",
            Playability.DvBaseLayerDecoderUnavailable("c2.dolby.decoder", "hdr10", promisedProfile = 10)
                .failureClassification(),
        )
        listOf(PlannedVideoRoute.NativeDolbyVision, PlannedVideoRoute.Unspecified).forEach {
            assertEquals(
                null,
                preflightDolbyVisionProfile("dav1.10.06", it),
                "$it must keep playing Profile 10 files Media3 already handles, such as downloads",
            )
            assertEquals(8, preflightDolbyVisionProfile("dvhe.08.06", it))
        }
    }

    @Test
    fun baseLayerPlanRejectsAMissingBaseRangeInsteadOfAssumingSdr() {
        val route = plannedVideoRouteFor(
            decisionReason = org.siloserver.silo.model.playback.DECISION_REASON_CLIENT_DV8_BASE_LAYER,
            effectiveDynamicRange = null,
            clientTransformations = emptyList(),
        )
        assertEquals(PlannedVideoRoute.DolbyVisionBaseLayer(profile = 8, baseRange = ""), route)

        val verdict = evaluateDolbyVisionRoute(
            profile = 8,
            route = route,
            nativeHdr = HdrCapabilities(hdr10 = true, hlg = true),
        )
        assertEquals(
            Playability.DvBaseLayerOutputMismatch(profile = 8, baseRange = ""),
            verdict,
            "a base-layer plan that names no range cannot be verified and must not be read as SDR",
        )
        assertEquals(
            Playability.Supported,
            evaluateDolbyVisionRoute(
                profile = 8,
                route = PlannedVideoRoute.DolbyVisionBaseLayer(profile = 8, baseRange = "sdr"),
                nativeHdr = HdrCapabilities(),
            ),
            "an explicit SDR base needs no HDR output",
        )
    }

    @Test
    fun playbackDisplayBindingReleasesOnlyItsOwnClaim() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = PlaybackCapabilityDetector(
            context = context,
            audioCapabilityManager = AudioCapabilityManager(context),
            libassBridge = LibassBridge(false),
            buildIdentity = SiloClientBuildIdentity(buildNumber = "test", channel = "test"),
        )

        // Player-to-player navigation: the incoming player binds while the
        // outgoing player is still composed, then the outgoing one disposes.
        val outgoing = detector.bindPlaybackDisplay(1)
        assertEquals(1, detector.playbackDisplayId)
        val incoming = detector.bindPlaybackDisplay(2)
        assertEquals(2, detector.playbackDisplayId)
        assertFalse(outgoing.isActive)
        assertTrue(incoming.isActive)

        outgoing.release()
        assertEquals(2, detector.playbackDisplayId, "the stale player must not clear the newer binding")
        assertTrue(incoming.isActive)

        incoming.release()
        assertEquals(null, detector.playbackDisplayId)
        assertFalse(incoming.isActive)

        // Releasing twice, or releasing after a later rebind, stays a no-op.
        val rebound = detector.bindPlaybackDisplay(3)
        incoming.release()
        outgoing.release()
        assertEquals(3, detector.playbackDisplayId)
        rebound.release()
        assertEquals(null, detector.playbackDisplayId)
    }

    @Test
    fun abandoningASpeculativeClaimRestoresTheCommittedPlayersBinding() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = PlaybackCapabilityDetector(
            context = context,
            audioCapabilityManager = AudioCapabilityManager(context),
            libassBridge = LibassBridge(false),
            buildIdentity = SiloClientBuildIdentity(buildNumber = "test", channel = "test"),
        )

        // A committed player owns display 1. A speculative composition for a
        // second player binds display 2, then is abandoned before commit.
        val committed = detector.bindPlaybackDisplay(1)
        committed.onRemembered()
        val speculative = detector.bindPlaybackDisplay(2)
        assertEquals(2, detector.playbackDisplayId)
        assertFalse(committed.isActive)

        speculative.onAbandoned()

        assertEquals(1, detector.playbackDisplayId, "the committed player's display must come back")
        assertTrue(committed.isActive, "the committed player's binding must be live again")

        committed.onForgotten()
        assertEquals(null, detector.playbackDisplayId)
    }
}
