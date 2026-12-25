package org.siloserver.silo.model.playback

import io.ktor.client.plugins.logging.DEFAULT
import io.ktor.client.plugins.logging.Logger
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Transient
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonNull

@Serializable
enum class PlayMethod {
    @SerialName("direct") DIRECT,
    @SerialName("remux") REMUX,
    @SerialName("transcode") TRANSCODE
}

@Serializable
data class PlaybackSessionResponse(
    @SerialName("session_id") val sessionId: String,
    @SerialName("user_id") val userId: Int,
    @SerialName("profile_id") val profileId: String? = null,
    @SerialName("media_file_id") val mediaFileId: Int,
    @SerialName("play_method") val playMethod: PlayMethod,
    val position: Double = 0.0,
    @SerialName("is_paused") val isPaused: Boolean = false,
    @SerialName("stream_url") val streamUrl: String,
    @SerialName("audio_track_index") val audioTrackIndex: Int = 0,
    @SerialName("duration_seconds") val durationSeconds: Double? = null,
    @SerialName("subtitle_urls") val subtitleUrls: List<PlayerSubtitleInfo>? = null,
    @SerialName("playback_info") val playbackInfo: PlaybackInfo? = null,
    @SerialName("playback_plan")
    @Serializable(with = TolerantPlaybackPlanSerializer::class)
    val playbackPlan: PlaybackExecutionPlan? = null,
)

@Serializable
data class PlaybackInfo(
    @SerialName("stream_type") val streamType: String? = null,
    @SerialName("transcode_audio") val transcodeAudio: Boolean = false,
    @SerialName("video_codec") val videoCodec: String? = null,
    @SerialName("audio_codec") val audioCodec: String? = null
)

@Serializable
data class PlayerSubtitleInfo(
    val index: Int,
    val language: String? = null,
    val codec: String? = null,
    val label: String? = null,
    val source: String? = null,
    val forced: Boolean? = null,
    val url: String,
    /** The server's SDH flag; a label naming SDH counts too ([isHearingImpaired]). */
    @SerialName("hearing_impaired") val hearingImpaired: Boolean? = null,
    /** Catalog-facing identity retained when a mounted artifact has a generic runtime label. */
    @SerialName("catalog_label") val catalogLabel: String? = null,
    /** Catalog provenance retained separately from the runtime artifact source. */
    @SerialName("catalog_source") val catalogSource: String? = null,
    /** Catalog default marker; playback-session artifact rows do not carry it themselves. */
    @SerialName("default") val isDefault: Boolean? = null,
    /** Persistent provider download identity; distinct from the mutable combined artifact [index]. */
    @SerialName("download_id") val downloadId: Int? = null,
    /** Optional exact Media3 Format.id retained by client-created/local rows. */
    @SerialName("media_track_id") val mediaTrackId: String? = null,
    /** Exact protocol-v3 server identity from the authoritative subtitle inventory. */
    @SerialName("server_track_id") val serverTrackId: String? = null,
    /** Protocol-v3 representation: `sidecar` or `burn_in_only`. */
    @SerialName("server_delivery") val serverDelivery: String? = null,
    /** Exact original-container track ID selected by a v3 embedded decision. */
    @SerialName("native_container_track_id") val nativeContainerTrackId: String? = null,
    /**
     * The embedded row's track ID in the original file, set only while the
     * player plays that file unmodified, so it names the text track Media3
     * lists for this row even when the row itself is delivered as a sidecar.
     * Unlike [nativeContainerTrackId] it does not make the row switchable.
     */
    @SerialName("source_container_track_id") val sourceContainerTrackId: String? = null,
    /**
     * The HLS rendition a v3 transcode decision carries this selected row in.
     * Such a row has no URL: the stream itself delivers the track.
     */
    @SerialName("hls_rendition") val hlsRendition: SubtitleHlsRendition? = null,
    /** The inventory's `sync_key`: present when the server can sync this track to the audio. */
    @SerialName("sync_key") val syncKey: String? = null,
    /** The server's file of this track, also set where the stream carries the track and [url] is blank. */
    @SerialName("sidecar_url") val sidecarUrl: String? = null,
    /**
     * The inventory's `font_bundle_url`: the fonts attached to the video, for
     * drawing this ASS track when it is delivered as a sidecar.
     */
    @SerialName("font_bundle_url") val fontBundleUrl: String? = null,
    /**
     * No route can show this server track ([isUnplayableSubtitle]). Pickers
     * list it disabled and Auto never picks it; the row stays so the
     * combined ordinals keep their places.
     */
    val unplayable: Boolean = false,
)

/**
 * An HLS `SUBTITLES` rendition (`EXT-X-MEDIA` with `GROUP-ID` [groupId] and
 * `NAME` [name]) in the stream Media3 is playing.
 */
@Serializable
data class SubtitleHlsRendition(
    @SerialName("group_id") val groupId: String,
    val name: String,
    /**
     * 1-based place in the group, present only when the stream lists every
     * embedded text track as a rendition: the player can then switch to this
     * track on the stream it already plays.
     */
    val index: Int? = null,
) {
    /**
     * The `Format.id` Media3's `HlsPlaylistParser` gives the rendition:
     * `"<GROUP-ID>:<NAME>"`, kept unchanged by `HlsMediaPeriod`. A merged
     * source prefixes it with its child index (`0:subs:Subtitles`).
     */
    val media3TrackId: String
        get() = "$groupId:$name"
}

/**
 * Whether this row represents a subtitle artifact downloaded onto this Android
 * device, rather than a server-managed provider download in the v3 inventory.
 */
fun PlayerSubtitleInfo.isLocalDownloadedSubtitle(): Boolean =
    serverTrackId == null && serverDelivery == null &&
        (downloadId != null ||
            source.equals("downloaded", ignoreCase = true) ||
            catalogSource.equals("downloaded", ignoreCase = true))

/**
 * Granular HDR support advertised by the client. Optional; absent means the
 * server uses the legacy [ClientCodecCapabilities.hdr] boolean for SDR-vs-HDR
 * version selection.
 *
 * Dolby Vision profile numbers map to MediaCodec constants:
 *   - 4 = `DolbyVisionProfileDvheDtr`
 *   - 5 = `DolbyVisionProfileDvheStn`
 *   - 6 = `DolbyVisionProfileDvheDth`
 *   - 7 = `DolbyVisionProfileDvheDtb` (BL+EL; requires DV and HEVC concurrency)
 *   - 8 = `DolbyVisionProfileDvheSt`
 */
@Serializable
data class HdrCapabilities(
    val hdr10: Boolean = false,
    @SerialName("hdr10_plus") val hdr10Plus: Boolean = false,
    val hlg: Boolean = false,
    @SerialName("dolby_vision_profiles") val dolbyVisionProfiles: List<Int> = emptyList(),
    /**
     * Per-profile decoder bounds. Once any entry is present the server requires
     * one for every profile in [dolbyVisionProfiles]; an advertised profile
     * without bounds is then refused rather than assumed unbounded.
     */
    @SerialName("dolby_vision_profile_levels")
    val dolbyVisionProfileLevels: List<DolbyVisionProfileCapability> = emptyList(),
)

/**
 * Decoder bounds for one Dolby Vision profile. [maxLevel] is the Dolby Vision
 * level (1..13). An empty [blCompatibilityIds] means every base-layer
 * compatibility id is accepted for the profile.
 */
@Serializable
data class DolbyVisionProfileCapability(
    val profile: Int,
    @SerialName("max_level") val maxLevel: Int,
    @SerialName("bl_compatibility_ids") val blCompatibilityIds: List<Int> = emptyList(),
)

/** How the active display's HDR facts were obtained. */
const val OUTPUT_HDR_EVIDENCE_EXACT = "exact"

/** The display could not be probed; the server must not infer native output. */
const val OUTPUT_HDR_EVIDENCE_UNKNOWN = "unknown"

/**
 * Raw facts about the display that currently owns the playback surface, kept
 * separate from [PlaybackOutputContext.hdrDetails] (decoder ∩ display) so the
 * server can distinguish "confirmed SDR" from "could not probe".
 */
@Serializable
data class PlaybackOutputDisplay(
    /** [OUTPUT_HDR_EVIDENCE_EXACT] or [OUTPUT_HDR_EVIDENCE_UNKNOWN]. */
    @SerialName("hdr_evidence") val hdrEvidence: String,
    /** Display-reported HDR types, independent of any decoder. */
    @SerialName("hdr_types") val hdrTypes: HdrCapabilities = HdrCapabilities(),
    /** Platform display identity (Android display id), for diagnostics. */
    @SerialName("display_id") val displayId: String? = null,
)

/**
 * Audio passthrough support advertised by the client — what the connected sink
 * (HDMI receiver, soundbar, headphones) can decode bit-exact. Distinct from
 * [ClientCodecCapabilities.codecsAudio], which describes what the client can
 * decode in software/hardware. Passthrough capability comes from
 * `AudioCapabilities.getCapabilities` / `AudioCapabilitiesReceiver`.
 */
@Serializable
data class AudioPassthroughEntry(
    val codec: String,
    @SerialName("channel_counts") val channelCounts: List<Int> = emptyList(),
    val layouts: List<String> = emptyList(),
)

@Serializable
data class AudioPassthroughCapabilities(
    @SerialName("passthrough_codecs") val passthroughCodecs: List<String> = emptyList(),
    @SerialName("spatializer_enabled") val spatializerEnabled: Boolean = false,
    @SerialName("max_channels") val maxChannels: Int = 2,
    /** Exact encoded-audio layouts verified against the current output route. */
    val entries: List<AudioPassthroughEntry> = emptyList(),
)

@Serializable
data class VideoDecodeCapability(
    val codec: String,
    @SerialName("decoder_name") val decoderName: String? = null,
    val profiles: List<String> = emptyList(),
    val levels: List<Int> = emptyList(),
    @SerialName("bit_depths") val bitDepths: List<Int> = emptyList(),
    @SerialName("max_width") val maxWidth: Int? = null,
    @SerialName("max_height") val maxHeight: Int? = null,
    @SerialName("max_frame_rate") val maxFrameRate: Double? = null,
    @SerialName("max_bitrate_kbps") val maxBitrateKbps: Int? = null,
    val hardware: Boolean,
)

@Serializable
data class ClientCodecCapabilities(
    /**
     * How the video capability list was obtained. Android probes
     * `MediaCodecList` for concrete profile/level/bit-depth tuples, so it
     * advertises [CAPABILITY_EVIDENCE_EXACT] — the only tier the server will
     * strictly validate against, and the only one that earns audio passthrough.
     */
    @SerialName("video_evidence") val videoEvidence: String = CAPABILITY_EVIDENCE_EXACT,
    /** Evidence tier for the audio lists, on the same scale as [videoEvidence]. */
    @SerialName("audio_evidence") val audioEvidence: String = CAPABILITY_EVIDENCE_EXACT,
    @SerialName("codecs_video") val codecsVideo: List<String> = emptyList(),
    // Hardware-decodable subset. In the Media3-only protocol this currently
    // equals codecsVideo; it remains on the wire for older server readers.
    @SerialName("codecs_video_hardware") val codecsVideoHardware: List<String> = emptyList(),
    @SerialName("codecs_audio") val codecsAudio: List<String> = emptyList(),
    val containers: List<String> = emptyList(),
    @SerialName("max_resolution") val maxResolution: String? = null,
    val hdr: Boolean = false,
    @SerialName("hdr_details") val hdrDetails: HdrCapabilities? = null,
    @SerialName("audio_passthrough") val audioPassthrough: AudioPassthroughCapabilities? = null,
    @SerialName("video_decode") val videoDecode: List<VideoDecodeCapability> = emptyList(),
)

@Serializable
enum class PlaybackDelivery {
    @SerialName("original_http") ORIGINAL_HTTP,
    @SerialName("server_remux_hls") SERVER_REMUX_HLS,
    @SerialName("server_remux_progressive") SERVER_REMUX_PROGRESSIVE,
    @SerialName("server_transcode_hls") SERVER_TRANSCODE_HLS,
    @SerialName("client_local_normalization") CLIENT_LOCAL_NORMALIZATION,
}

@Serializable
enum class PlaybackRouteFamily {
    @SerialName("platform_native") PLATFORM_NATIVE,
    @SerialName("compatibility_direct") COMPATIBILITY_DIRECT,
    @SerialName("server_adaptive") SERVER_ADAPTIVE,
    @SerialName("client_normalized") CLIENT_NORMALIZED,
}

/**
 * The player-facing projection of a [PlaybackPlanV3], built by
 * `PlaybackV3Session.toSessionResponse`. It is a UI view of the plan, not a wire
 * type of its own: the server's neutral contract has no notion of a client
 * engine or route family, so those are derived here from the plan's delivery.
 */
@Serializable
data class PlaybackExecutionPlan(
    @SerialName("plan_id") val planId: String,
    @SerialName("protocol_version") val protocolVersion: Int = PLAYBACK_PROTOCOL_V3,
    val delivery: PlaybackDelivery,
    @SerialName("route_family") val routeFamily: PlaybackRouteFamily,
    val stream: PlaybackStreamRequest = PlaybackStreamRequest(),
    val timeline: PlaybackTimeline = PlaybackTimeline(),
    @SerialName("selected_tracks") val selectedTracks: SelectedPlaybackTracks = SelectedPlaybackTracks(),
    val source: PlaybackSourceMetadata = PlaybackSourceMetadata(),
    val claims: PlaybackValidationClaims = PlaybackValidationClaims(),
    val transformations: List<PlaybackTransformationV3> = emptyList(),
    @SerialName("applied_quirks") val appliedQuirks: List<PlaybackAppliedQuirkV3> = emptyList(),
    @SerialName("runtime_corrections") val runtimeCorrections: List<String> = emptyList(),
    @SerialName("available_qualities") val availableQualities: List<PlaybackAvailableQualityV3> = emptyList(),
    @SerialName("degradation_warnings") val degradationWarnings: List<PlaybackDegradationWarning> = emptyList(),
    @SerialName("decision_trace") val decisionTrace: List<String> = emptyList(),
    @SerialName("requested_media_file_id") val requestedMediaFileId: Int? = null,
    @SerialName("effective_media_file_id") val effectiveMediaFileId: Int? = null,
    /**
     * What the plan delivers (resolution, bitrate). The Quality menu reads it
     * to mark the entry a stored resolution preference actually landed on.
     */
    @SerialName("effective_recipe") val effectiveRecipe: PlaybackEffectiveRecipeV3? = null,
    /**
     * The source file as the server describes it, unlike [source], which
     * describes what is delivered. The Quality menu reads its height and
     * bitrate to tell a plan that plays the source from a conversion.
     */
    @SerialName("source_file") val sourceFile: PlaybackSourceDescriptorV3 = PlaybackSourceDescriptorV3(),
    /** [PlaybackPlanV3.bandwidthLimit]: a learned limit lowered this Auto plan. */
    @SerialName("bandwidth_limit") val bandwidthLimit: PlaybackBandwidthLimitV3? = null,
    /** [PlaybackPlanV3.activeQuality]. */
    @SerialName("active_quality") val activeQuality: String? = null,
    /** [PlaybackPlanV3.activeQualityReported]; never read from the wire. */
    @Transient val activeQualityReported: Boolean = false,
    /**
     * The plan's attempt asked Silo Direct and kept a client's answer
     * ([PlaybackPlanV3.directSource]), or a Direct-only device sent it with no
     * answer ([PlaybackPlanV3.localOnlyScope]), so a Direct-only device judges
     * it by Silo rule 5 and its stream may take the Local route in a Watch
     * Party; never read from the wire.
     */
    @Transient val askedSiloDirect: Boolean = false,
)

/**
 * Deserializes a [PlaybackExecutionPlan] but yields `null` when the value is
 * present-but-malformed (a missing required field such as
 * `plan_id`/`delivery`/`route_family`, a malformed `degradation_warnings[]`
 * entry, or an unknown enum value). Without this, a single missing field throws
 * [SerializationException] and fails the decode of the ENTIRE session-start
 * response — turning an HTTP-200 into a NetworkError so playback never starts.
 */
@OptIn(ExperimentalSerializationApi::class)
internal object TolerantPlaybackPlanSerializer : KSerializer<PlaybackExecutionPlan?> {
    private val delegate = PlaybackExecutionPlan.serializer()
    private val logger = Logger.DEFAULT
    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun deserialize(decoder: Decoder): PlaybackExecutionPlan? {
        val jsonDecoder = decoder as? JsonDecoder
            ?: return runCatching { delegate.deserialize(decoder) }.getOrNull()
        val element = jsonDecoder.decodeJsonElement()
        if (element is JsonNull) return null
        return try {
            jsonDecoder.json.decodeFromJsonElement(delegate, element)
        } catch (e: SerializationException) {
            logger.log("Dropping malformed legacy playback_plan: ${e.message}")
            null
        }
    }

    override fun serialize(encoder: Encoder, value: PlaybackExecutionPlan?) {
        if (value == null) encoder.encodeNull() else delegate.serialize(encoder, value)
    }
}

@Serializable
data class PlaybackStreamRequest(
    val url: String? = null,
    @SerialName("stream_type") val streamType: String? = null,
    @SerialName("play_method") val playMethod: PlayMethod? = null,
)

@Serializable
data class PlaybackTimeline(
    @SerialName("player_start_seconds") val playerStartSeconds: Double = 0.0,
    @SerialName("stream_origin_seconds") val streamOriginSeconds: Double = 0.0,
    @SerialName("timeline_offset_seconds") val timelineOffsetSeconds: Double = 0.0,
    @SerialName("can_seek_anywhere") val canSeekAnywhere: Boolean = true,
    @SerialName("source_start_seconds") val sourceStartSeconds: Double = 0.0,
    @SerialName("seek_window_start_seconds") val seekWindowStartSeconds: Double? = null,
    @SerialName("seek_window_end_seconds") val seekWindowEndSeconds: Double? = null,
    @SerialName("seek_restoration") val seekRestoration: String = "player_position",
)

@Serializable
data class SelectedPlaybackTracks(
    @SerialName("audio_index") val audioIndex: Int? = null,
    @SerialName("subtitle_index") val subtitleIndex: Int? = null,
)

@Serializable
data class PlaybackSourceMetadata(
    @SerialName("media_file_id") val mediaFileId: Int? = null,
    val container: String? = null,
    @SerialName("video_codec") val videoCodec: String? = null,
    @SerialName("audio_codec") val audioCodec: String? = null,
    val resolution: String? = null,
    @SerialName("hdr_format") val hdrFormat: String? = null,
    @SerialName("color_range") val colorRange: String? = null,
    @SerialName("dolby_vision_profile") val dolbyVisionProfile: Int? = null,
    @SerialName("subtitle_codec") val subtitleCodec: String? = null,
    @SerialName("letterbox_top_fraction") val letterboxTopFraction: Double = 0.0,
    @SerialName("letterbox_bottom_fraction") val letterboxBottomFraction: Double = 0.0,
)

@Serializable
data class PlaybackValidationClaims(
    val video: VideoValidationClaims = VideoValidationClaims(),
    val audio: AudioValidationClaims = AudioValidationClaims(),
    val subtitles: SubtitleValidationClaims = SubtitleValidationClaims(),
)

@Serializable
data class VideoValidationClaims(
    @SerialName("hdr10") val hdr10: Boolean = false,
    @SerialName("hdr10_plus") val hdr10Plus: Boolean = false,
    val hlg: Boolean = false,
    @SerialName("dolby_vision") val dolbyVision: Boolean = false,
    @SerialName("dolby_vision_reason") val dolbyVisionReason: String? = null,
)

@Serializable
data class AudioValidationClaims(
    val codec: String? = null,
    val passthrough: Boolean = false,
    @SerialName("atmos_preserved") val atmosPreserved: Boolean = false,
    @SerialName("dts_variant") val dtsVariant: String? = null,
    val reason: String? = null,
)

@Serializable
data class SubtitleValidationClaims(
    @SerialName("ass_styling_preserved") val assStylingPreserved: Boolean = false,
    @SerialName("bitmap_overlay") val bitmapOverlay: Boolean = false,
    @SerialName("bitmap_sidecar") val bitmapSidecar: Boolean = false,
    val reason: String? = null,
)

@Serializable
data class PlaybackDegradationWarning(
    val code: String,
    val message: String,
)

/**
 * Everything the server needs to know about *this device and its current
 * output route*, as opposed to the codec lists in [ClientCodecCapabilities].
 *
 * There is deliberately no `platform` field and no second `features` list here:
 * feature advertisement lives exclusively in the request's top-level
 * `client_features`, and the platform is inferred by the server from the
 * capability evidence and delivery classes it is given.
 */
@Serializable
data class ClientPlaybackContext(
    @SerialName("protocol_version") val protocolVersion: Int = PLAYBACK_PROTOCOL_V3,
    @SerialName("form_factor") val formFactor: String,
    @SerialName("app_version") val appVersion: String,
    /**
     * CI's build counter behind [appVersion], so two builds sharing a version
     * name are still distinguishable in the server's session/activity views.
     * Null where the platform has no such value.
     */
    @SerialName("app_build") val appBuild: String? = null,
    /** How this build was distributed — "release" / "sideload" / "dev". */
    @SerialName("app_channel") val appChannel: String? = null,
    val device: PlaybackDeviceContext = PlaybackDeviceContext(),
    val output: PlaybackOutputContext = PlaybackOutputContext(),
    /**
     * What this client is willing and able to play, keyed by delivery class
     * ([DELIVERY_CLASS_ORIGINAL_HTTP], [DELIVERY_CLASS_PROGRESSIVE],
     * [DELIVERY_CLASS_HLS]). Replaces the old engine self-description: the
     * server negotiates against transports, not against a client's internal
     * player component names.
     */
    val deliveries: Map<String, DeliveryCapability> = emptyMap(),
)

/**
 * Neutral device identity. Everything platform-specific — SoC, build
 * fingerprint, SDK level, ABIs — goes in [platformDetails] as opaque
 * string pairs so the server can key device quirks on it without the contract
 * growing an Android-shaped hole.
 */
@Serializable
data class PlaybackDeviceContext(
    val platform: String? = null,
    @SerialName("os_version") val osVersion: String? = null,
    val manufacturer: String? = null,
    val model: String? = null,
    @SerialName("platform_details") val platformDetails: Map<String, String> = emptyMap(),
)

@Serializable
data class PlaybackOutputContext(
    @SerialName("hdr_details") val hdrDetails: HdrCapabilities? = null,
    @SerialName("audio_passthrough") val audioPassthrough: AudioPassthroughCapabilities? = null,
    @SerialName("current_sink") val currentSink: String? = null,
    @SerialName("sink_type") val sinkType: String? = null,
    /**
     * Opaque token identifying the current output route. The server only ever
     * compares it for equality — Android supplies its route generation
     * stringified, Apple a synthetic sink hash, web omits it.
     */
    @SerialName("output_context_id") val outputContextId: String? = null,
    /**
     * Raw active-display facts with an evidence marker. Additive: older servers
     * ignore it and keep reading [hdrDetails].
     */
    val display: PlaybackOutputDisplay? = null,
)

/** What the client can do with one delivery class. */
@Serializable
data class DeliveryCapability(
    /** Whether the client is *willing* to be routed here. */
    val enabled: Boolean = true,
    /** Whether the client is *able* to play it at all on this device. */
    @SerialName("supported_on_device") val supportedOnDevice: Boolean = true,
    /** Diagnostics only; the server never routes on this string. */
    @SerialName("failure_reason") val failureReason: String? = null,
    val containers: List<String> = emptyList(),
    @SerialName("video_codecs") val videoCodecs: List<String> = emptyList(),
    @SerialName("audio_decode_codecs") val audioDecodeCodecs: List<String> = emptyList(),
    @SerialName("audio_passthrough_codecs") val audioPassthroughCodecs: List<String> = emptyList(),
    @SerialName("max_channels") val maxChannels: Int? = null,
    @SerialName("hdr_details") val hdrDetails: HdrCapabilities? = null,
    val subtitles: DeliverySubtitleCapabilities = DeliverySubtitleCapabilities(),
    val features: List<String> = emptyList(),
    val transformations: List<PlaybackTransformationV3> = emptyList(),
    @SerialName("auth_header_refresh") val authHeaderRefresh: Boolean = false,
    @SerialName("validated_claims") val validatedClaims: List<String> = emptyList(),
)

@Serializable
data class NativeEmbeddedSubtitleCapability(
    val container: String,
    val codecs: List<String>,
    @SerialName("track_identity") val trackIdentity: String,
    @SerialName("ass_styling") val assStyling: Boolean = false,
    @SerialName("font_attachments") val fontAttachments: Boolean = false,
)

@Serializable
data class DeliverySubtitleCapabilities(
    @SerialName("native_embedded") val nativeEmbedded: List<NativeEmbeddedSubtitleCapability> = emptyList(),
    @SerialName("embedded_text") val embeddedText: Boolean = true,
    @SerialName("sidecar_text") val sidecarText: Boolean = true,
    @SerialName("ass_styling") val assStyling: Boolean = false,
    @SerialName("embedded_bitmap") val embeddedBitmap: Boolean = false,
    @SerialName("sidecar_bitmap") val sidecarBitmap: Boolean = false,
    @SerialName("font_attachments") val fontAttachments: Boolean = false,
)
