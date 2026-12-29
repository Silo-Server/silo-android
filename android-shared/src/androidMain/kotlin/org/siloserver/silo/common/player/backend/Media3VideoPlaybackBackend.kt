package org.siloserver.silo.common.player.backend

import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import org.siloserver.silo.common.player.AudioTrackManager
import org.siloserver.silo.common.player.BaseLayerDecoderMismatch
import org.siloserver.silo.common.player.SiloPlayerFactory
import org.siloserver.silo.common.player.VideoPlayerMediaSpec
import org.siloserver.silo.common.player.currentSiloMountInstanceId
import org.siloserver.silo.common.player.mountVideoMedia
import org.siloserver.silo.common.player.refreshMountedVideoMedia
import org.siloserver.silo.common.player.video.VideoPlayerTrackEntry
import org.siloserver.silo.common.player.video.VideoTrackSelectionCoordinator
import org.siloserver.silo.model.playback.AudioPassthroughCapabilities
import org.siloserver.silo.model.playback.HdrCapabilities
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity

@UnstableApi
class Media3VideoPlaybackBackend(
    private val playerFactory: SiloPlayerFactory,
    private val audioTrackManager: AudioTrackManager,
    private val trackSelectionCoordinator: VideoTrackSelectionCoordinator,
    override val player: Player,
) : VideoPlaybackBackend {
    override val kind: VideoPlaybackBackendKind = VideoPlaybackBackendKind.Media3
    override val capabilities: VideoBackendCapabilities = VideoBackendCapabilities.media3()

    private var mountedSpec: VideoPlayerMediaSpec? = null
    // A recreated screen wraps the player it left playing, so start from the
    // mount that player already has rather than from no mount at all.
    @Volatile
    private var currentMountInstanceId: Long? = player.currentSiloMountInstanceId()

    override val activeMountInstanceId: Long?
        get() = currentMountInstanceId

    override val baseLayerDecoderMismatch: kotlinx.coroutines.flow.StateFlow<BaseLayerDecoderMismatch?>
        get() = playerFactory.baseLayerDecoderMismatch(player)

    override val decodedDynamicRange: kotlinx.coroutines.flow.StateFlow<org.siloserver.silo.common.player.DecodedVideoDynamicRangeSample>
        get() = playerFactory.decodedDynamicRange(player)

    override val connectionPath: kotlinx.coroutines.flow.Flow<org.siloserver.silo.common.player.ConnectionPathLabel?>
        get() = playerFactory.connectionPath

    override val loadingSubtitleFonts: kotlinx.coroutines.flow.Flow<Boolean>
        get() = playerFactory.loadingSubtitleFonts

    override val subtitleRendererLabel: kotlinx.coroutines.flow.Flow<String>
        get() = playerFactory.subtitleRendererLabel

    override fun mount(
        spec: VideoPlayerMediaSpec,
        startPositionMs: Long,
        playWhenReady: Boolean,
    ) {
        mountedSpec = spec
        currentMountInstanceId = mountVideoMedia(
            player = player,
            playerFactory = playerFactory,
            spec = spec,
            startPositionMs = startPositionMs,
            playWhenReady = playWhenReady,
        )
    }

    override fun refresh(spec: VideoPlayerMediaSpec) {
        mountedSpec = spec
        currentMountInstanceId = refreshMountedVideoMedia(
            player = player,
            playerFactory = playerFactory,
            spec = spec,
        )
    }

    override fun selectSubtitle(track: VideoPlayerTrackEntry?): Boolean {
        if (track?.subtitle != null && mountedSpec == null) return false
        return trackSelectionCoordinator.selectSubtitle(
            player = player,
            playerFactory = playerFactory,
            mediaSpec = mountedSpec,
            selectedTrack = track,
            onRemounted = { currentMountInstanceId = it },
        )
    }

    override fun selectMountedSubtitle(
        identity: SubtitleIdentity,
    ): Boolean = trackSelectionCoordinator.selectMountedSubtitle(
        player = player,
        identity = identity,
    )

    override fun selectMountedSubtitle(
        subtitles: List<PlayerSubtitleInfo>,
        selectedIndex: Int,
    ): Boolean = trackSelectionCoordinator.selectMountedSubtitle(
        player = player,
        subtitles = subtitles,
        selectedIndex = selectedIndex,
    )

    override fun selectAudioTrack(track: VideoPlayerTrackEntry) {
        trackSelectionCoordinator.selectAudioTrack(
            player = player,
            audioTrackManager = audioTrackManager,
            selectedTrack = track,
        )
    }

    override fun applyTrackSelection(
        audioCaps: AudioPassthroughCapabilities,
        displayHdr: HdrCapabilities,
        preferredAudioLanguage: String?,
        preferredTextLanguage: String?,
        hdrEnabled: Boolean,
        decodedAudioForSpeed: Boolean,
    ): Boolean =
        playerFactory.applyTrackSelectionPresets(
            player = player,
            audioCaps = audioCaps,
            displayHdr = displayHdr,
            preferredAudioLanguage = preferredAudioLanguage,
            preferredTextLanguage = preferredTextLanguage,
            hdrEnabled = hdrEnabled,
            decodedAudioForSpeed = decodedAudioForSpeed,
        )

    override fun needsRemountForDecodedAudio(): Boolean = playerFactory.needsRemountForDecodedAudio()

    override fun release() {
        currentMountInstanceId = null
        playerFactory.releasePlayer(player)
    }

}
