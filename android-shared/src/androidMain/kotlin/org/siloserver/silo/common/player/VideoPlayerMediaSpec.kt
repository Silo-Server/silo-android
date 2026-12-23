package org.siloserver.silo.common.player

import androidx.media3.common.PlaybackException
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.analytics.AnalyticsListener
import org.siloserver.silo.model.playback.PlayMethod
import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackExecutionPlan
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.SubtitleMediaIdentity
import org.siloserver.silo.model.playback.isLocalDownloadedSubtitle
import org.siloserver.silo.playback.canonicalSubtitleCodecFamily
import org.siloserver.silo.playback.canonicalSubtitleLanguage
import org.siloserver.silo.playback.isBitmapSubtitleCodecFamily
import org.siloserver.silo.playback.isClientMountableBitmapCodecFamily
import org.siloserver.silo.playback.subtitleLabelIndicatesHearingImpaired

/**
 * Mounts only the selected artifact. Explicit embedded decisions, including a
 * track the HLS stream carries as a rendition, mount none.
 */
fun subtitlesForVideoMediaMount(
    subtitles: List<PlayerSubtitleInfo>,
    playbackPlan: PlaybackExecutionPlan?,
    subtitleIdentity: SubtitleIdentity,
    preferMuxedTracks: Boolean = false,
): List<PlayerSubtitleInfo> {
    if (playbackPlan == null) return subtitles

    val selected = when (subtitleIdentity) {
        is SubtitleIdentity.ServerSidecar -> {
            subtitleIdentity.serverIndex
                .takeIf { it == playbackPlan.selectedTracks.subtitleIndex }
                ?.let { serverIndex ->
                    subtitles.singleOrNull { subtitle ->
                        subtitle.index == serverIndex && !subtitle.isLocalDownloadedSubtitle()
                    }
                }
                ?.takeUnless { row ->
                    row.hlsRendition != null ||
                        preferMuxedTracks && row.isMuxedInDirectPlayStream(playbackPlan)
                }
        }
        is SubtitleIdentity.Downloaded -> subtitles.singleOrNull { subtitle ->
            subtitle.isLocalDownloadedSubtitle() &&
                subtitle.downloadId == subtitleIdentity.downloadId
        }
        is SubtitleIdentity.LocalMedia3 -> subtitles.selectLocalMedia3Subtitle(
            subtitleIdentity.media,
        )
        SubtitleIdentity.Off,
        is SubtitleIdentity.ServerBurnIn,
        is SubtitleIdentity.Embedded,
        -> null
    }
    return listOfNotNull(selected)
}

/**
 * True when this inventory row describes a track that is muxed into the
 * stream Media3 is playing AND the client can render that track from the
 * stream itself, so no server artifact needs attaching for it.
 *
 * Only the untouched original carries the file's own tracks; every remux /
 * transcode delivery drops or rewrites them, and there the sidecar is the only
 * way to get the subtitle. Bitmap families the client cannot decode in-stream
 * are excluded too — for those the artifact (or burn-in) is the real path.
 */
internal fun PlayerSubtitleInfo.isMuxedInDirectPlayStream(plan: PlaybackExecutionPlan): Boolean {
    if (plan.delivery != PlaybackDelivery.ORIGINAL_HTTP) return false
    // Explicit server sidecars remain sidecars; only a selected embedded decision bypasses extraction.
    if (serverDelivery != null) return nativeContainerTrackId != null
    val embedded = catalogSource?.trim()?.equals("embedded", ignoreCase = true) == true ||
        (catalogSource == null && source?.trim()?.equals("embedded", ignoreCase = true) == true)
    if (!embedded) return false
    val family = canonicalSubtitleCodecFamily(codec ?: subtitleCodecFromUrl(url))
    return !isBitmapSubtitleCodecFamily(family) || isClientMountableBitmapCodecFamily(family)
}

private fun List<PlayerSubtitleInfo>.selectLocalMedia3Subtitle(
    identity: SubtitleMediaIdentity,
): PlayerSubtitleInfo? {
    identity.trackId?.let { trackId ->
        filter { subtitle ->
            subtitle.serverTrackId == null &&
                subtitle.serverDelivery == null &&
                subtitle.mediaTrackId == trackId
        }.singleOrNull()?.let { return it }
    }
    return filter { subtitle ->
        subtitle.serverTrackId == null &&
            subtitle.serverDelivery == null &&
            subtitle.matchesLocalMediaIdentity(identity)
    }.singleOrNull()
}

private fun PlayerSubtitleInfo.matchesLocalMediaIdentity(
    identity: SubtitleMediaIdentity,
): Boolean {
    val comparisons = listOfNotNull(
        identity.label?.let { expected ->
            (catalogLabel ?: label)?.trim()?.equals(expected.trim(), ignoreCase = true) == true
        },
        identity.language?.let { expected ->
            canonicalSubtitleLanguage(language) == canonicalSubtitleLanguage(expected)
        },
        identity.codecFamily?.let { expected ->
            canonicalSubtitleCodecFamily(codec ?: subtitleCodecFromUrl(url)) ==
                canonicalSubtitleCodecFamily(expected)
        },
        identity.forced?.let { expected -> forced == expected },
        identity.hearingImpaired?.let { expected ->
            subtitleLabelIndicatesHearingImpaired(catalogLabel ?: label) == expected
        },
    )
    return comparisons.isNotEmpty() && comparisons.all { it }
}

private fun subtitleCodecFromUrl(url: String): String? = url
    .substringBefore('?')
    .substringBefore('#')
    .substringAfterLast('/')
    .substringAfterLast('.', "")
    .takeIf(String::isNotBlank)

data class VideoPlayerMediaSpec(
    /**
     * Catalog identity of what is playing, carried onto the MediaItem for
     * media-session identity and playback diagnostics.
     */
    val contentId: String? = null,
    /** Immutable identity used to correlate asynchronous Media3 callbacks with this mount. */
    val mountToken: Long? = null,
    val streamUrl: String,
    val playMethod: PlayMethod,
    val delivery: PlaybackDelivery? = null,
    val serverUrl: String,
    val container: String? = null,
    val subtitles: List<PlayerSubtitleInfo> = emptyList(),
    val title: String? = null,
    val subtitle: String? = null,
    val artworkUrl: String? = null,
    val startPositionSeconds: Double = 0.0,
    val timelineOffsetSeconds: Double = 0.0,
    val durationSeconds: Double = 0.0,
    val audioPassthroughCodecs: List<String> = emptyList(),
    val requestHeaders: Map<String, String> = emptyMap(),
    /**
     * The plan's session when its attempt may send the account header to a
     * proxy origin ([org.siloserver.silo.model.playback.authorizedMediaOriginSessionId]),
     * else null. Belongs to the same plan as [streamUrl].
     */
    val authorizedMediaOriginSessionId: String? = null,
    val expectedDynamicRange: String? = null,
    val expectedColorRange: String? = null,
    val transformations: List<String> = emptyList(),
    val runtimeCorrections: List<String> = emptyList(),
    /**
     * Delivery-scoped validated claims the plan relies on
     * (for example [org.siloserver.silo.model.playback.CLIENT_DV8_BASE_LAYER_FALLBACK_V1_CLAIM]),
     * derived from the plan's decision reason. Drives renderer decoder routing.
     */
    val activeClaims: List<String> = emptyList(),
    /**
     * Whether this stream may take the active server's local route
     * ([streamMayTakeLocalRoute]). False for Watch Party playback, which stays
     * on the saved address it can always remount from, except a Direct-only
     * member's, which plays a regular plan only on that route (Silo rule 5).
     */
    val allowsLocalRoute: Boolean = false,
    /**
     * Whole-stream bitrate hint from the playback plan, in bits per second, for
     * progressive original-file streams whose container (such as Matroska) does
     * not expose per-track bitrates to Media3. Null for adaptive/HLS and local
     * routes so Media3's own track and fallback sizing stay in control.
     */
    val plannedBitrateBps: Long? = null,
) {
    val startPositionMs: Long
        get() {
            val seconds = if (startPositionSeconds.isFinite()) startPositionSeconds else 0.0
            return (seconds * 1000.0).toLong().coerceAtLeast(0L)
        }

    val durationMs: Long?
        get() {
            val seconds = durationSeconds.takeIf { it.isFinite() && it > 0.0 } ?: return null
            return (seconds * 1000.0).toLong().coerceAtLeast(1L)
        }
}

/**
 * Returns the server-reported whole-stream bitrate in bps when the active plan
 * delivers the untouched original file progressively, or null for adaptive/HLS,
 * transcoded, remuxed, or planless routes.
 */
fun plannedProgressiveBitrateBps(
    plan: PlaybackExecutionPlan?,
    delivery: PlaybackDelivery?,
): Long? {
    if (plan == null || delivery != PlaybackDelivery.ORIGINAL_HTTP) return null
    val bitrateKbps = plan.effectiveRecipe?.bitrateKbps?.takeIf { it > 0 }
        ?: plan.sourceFile.bitrateKbps.takeIf { it > 0 }
        ?: return null
    return bitrateKbps.toLong() * 1_000L
}

/**
 * A fatal extractor error can leave Media3 playing a single buffered frame
 * until the startup watchdog blames the decoder. Report damaged video through
 * the same mount checks as player errors before that timeout can fire.
 */
@UnstableApi
interface VideoPlaybackAnalyticsListener : AnalyticsListener {
    override fun onLoadError(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
        mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
        error: java.io.IOException,
        wasCanceled: Boolean,
    ) {
        if (eventTime.mediaPeriodId == null || eventTime.mediaPeriodId != eventTime.currentMediaPeriodId) return
        if (eventTime.videoMountToken() == null || !error.hasDamagedVideoSample()) return
        // Let Media3 deliver its fatal player error as the buffered prefix drains.
        // Forward immediately only when the startup watchdog could win that race.
        if (eventTime.totalBufferedDurationMs > DamagedVideoRecovery.MAX_READ_AHEAD_MS) return
        onPlayerError(
            eventTime,
            ExoPlaybackException.createForSource(error, PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED),
        )
    }
}

/** Returns the mount identity carried by the media item that produced this event. */
@UnstableApi
fun AnalyticsListener.EventTime.videoMountToken(): Long? {
    if (windowIndex < 0 || windowIndex >= timeline.windowCount) return null
    val mediaItem = timeline.getWindow(windowIndex, Timeline.Window()).mediaItem
    return (mediaItem.localConfiguration?.tag as? SiloMediaTransformTag)?.mountToken
}

/**
 * Outcome of attributing an `ExoPlayer` [PlaybackException] event to a video
 * mount token via `AnalyticsListener.EventTime`.
 */
sealed interface PlayerErrorMountAttribution {
    /** The error is attributed to the video mount identified by [mountToken]. */
    data class Attributed(val mountToken: Long) : PlayerErrorMountAttribution

    /**
     * The error carries a Media3 `mediaPeriodId` that was already evicted from
     * `DefaultAnalyticsCollector`'s tracker (so Media3 fell back to the
     * successor's current timeline). Must be dropped rather than attributed to
     * the successor mount.
     */
    data object StaleEvictedPeriod : PlayerErrorMountAttribution

    /** The event belongs to a non-video media item (for example an audiobook). */
    data object ForeignMediaItem : PlayerErrorMountAttribution

    /** The error has no period and no valid timeline window (e.g. player-level startup failure). */
    data object Unattributed : PlayerErrorMountAttribution
}

/**
 * Attributes an `ExoPlayer` [error] to an immutable video mount token.
 *
 * Media3's `DefaultAnalyticsCollector.getEventTimeForErrorEvent` looks up
 * `ExoPlaybackException.mediaPeriodId`; if that period has already been evicted
 * by a newer mount, Media3 falls back to `player.getCurrentTimeline()` with a
 * mismatched or null `eventTime.mediaPeriodId`. Checking
 * `errorPeriodId != null && mediaPeriodId != errorPeriodId` prevents an evicted
 * predecessor's failure from inheriting the successor's mount token.
 */
@UnstableApi
fun AnalyticsListener.EventTime.playerErrorMountAttribution(
    error: PlaybackException,
): PlayerErrorMountAttribution {
    val errorPeriodId = (error as? ExoPlaybackException)?.mediaPeriodId
    if (errorPeriodId != null && mediaPeriodId != errorPeriodId) {
        return PlayerErrorMountAttribution.StaleEvictedPeriod
    }
    if (windowIndex < 0 || windowIndex >= timeline.windowCount) {
        return PlayerErrorMountAttribution.Unattributed
    }
    val mediaItem = timeline.getWindow(windowIndex, Timeline.Window()).mediaItem
    val token = (mediaItem.localConfiguration?.tag as? SiloMediaTransformTag)?.mountToken
    return if (token != null) {
        PlayerErrorMountAttribution.Attributed(token)
    } else {
        PlayerErrorMountAttribution.ForeignMediaItem
    }
}
