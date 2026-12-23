package org.siloserver.silo.common.player

import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi

@OptIn(UnstableApi::class)
fun mountVideoMedia(
    player: Player,
    playerFactory: SiloPlayerFactory,
    spec: VideoPlayerMediaSpec,
    startPositionMs: Long = spec.startPositionMs,
    playWhenReady: Boolean = true,
): Long? {
    val mediaItem = playerFactory.buildMediaItem(
        contentId = spec.contentId,
        mountToken = spec.mountToken,
        streamUrl = spec.streamUrl,
        playMethod = spec.playMethod,
        delivery = spec.delivery,
        serverUrl = spec.serverUrl,
        container = spec.container,
        subtitles = spec.subtitles,
        title = spec.title,
        subtitle = spec.subtitle,
        artworkUrl = spec.artworkUrl,
        durationMs = spec.durationMs,
        timelineOffsetSeconds = spec.timelineOffsetSeconds,
        requestHeaders = spec.requestHeaders,
        expectedDynamicRange = spec.expectedDynamicRange,
        expectedColorRange = spec.expectedColorRange,
        transformations = spec.transformations,
        runtimeCorrections = spec.runtimeCorrections,
        activeClaims = spec.activeClaims,
        allowsLocalRoute = spec.allowsLocalRoute,
        plannedBitrateBps = spec.plannedBitrateBps,
        authorizedMediaOriginSessionId = spec.authorizedMediaOriginSessionId,
    )
    val mountInstanceId = mediaItem.siloMountInstanceId()
    player.setMediaItem(mediaItem, startPositionMs.coerceAtLeast(0L))
    player.prepare()
    player.playWhenReady = playWhenReady
    return mountInstanceId
}

@OptIn(UnstableApi::class)
fun refreshMountedVideoMedia(
    player: Player,
    playerFactory: SiloPlayerFactory,
    spec: VideoPlayerMediaSpec,
): Long? {
    val resumePositionMs = player.currentPosition.coerceAtLeast(0L)
    val wasPlaying = player.playWhenReady
    val mediaItem = playerFactory.buildMediaItem(
        contentId = spec.contentId,
        mountToken = spec.mountToken,
        streamUrl = spec.streamUrl,
        playMethod = spec.playMethod,
        delivery = spec.delivery,
        serverUrl = spec.serverUrl,
        container = spec.container,
        subtitles = spec.subtitles,
        title = spec.title,
        subtitle = spec.subtitle,
        artworkUrl = spec.artworkUrl,
        durationMs = spec.durationMs,
        timelineOffsetSeconds = spec.timelineOffsetSeconds,
        requestHeaders = spec.requestHeaders,
        expectedDynamicRange = spec.expectedDynamicRange,
        expectedColorRange = spec.expectedColorRange,
        transformations = spec.transformations,
        runtimeCorrections = spec.runtimeCorrections,
        activeClaims = spec.activeClaims,
        allowsLocalRoute = spec.allowsLocalRoute,
        plannedBitrateBps = spec.plannedBitrateBps,
        authorizedMediaOriginSessionId = spec.authorizedMediaOriginSessionId,
    )
    val mountInstanceId = mediaItem.siloMountInstanceId()
    player.setMediaItem(mediaItem, resumePositionMs)
    player.prepare()
    player.playWhenReady = wasPlaying
    return mountInstanceId
}

/** The Silo mount this item was built for, or null for an item Silo didn't mount. */
internal fun MediaItem.siloMountInstanceId(): Long? =
    (localConfiguration?.tag as? SiloMediaTransformTag)?.mountInstanceId

/**
 * The Silo mount [Player] is playing now. A backend created for a player that
 * outlived its screen starts from this, so the retained player's decoder
 * readings and mismatch reports still match the active mount.
 */
internal fun Player.currentSiloMountInstanceId(): Long? = currentMediaItem?.siloMountInstanceId()
