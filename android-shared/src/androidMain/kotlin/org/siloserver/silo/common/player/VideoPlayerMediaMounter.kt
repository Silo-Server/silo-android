package org.siloserver.silo.common.player

import androidx.annotation.OptIn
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
    )
    val mountInstanceId = (mediaItem.localConfiguration?.tag as? SiloMediaTransformTag)?.mountInstanceId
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
    )
    val mountInstanceId = (mediaItem.localConfiguration?.tag as? SiloMediaTransformTag)?.mountInstanceId
    player.setMediaItem(mediaItem, resumePositionMs)
    player.prepare()
    player.playWhenReady = wasPlaying
    return mountInstanceId
}
