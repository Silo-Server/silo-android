package org.siloserver.silo.common.player.backend

import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import org.siloserver.silo.common.player.BaseLayerDecoderMismatch
import org.siloserver.silo.common.player.VideoPlayerMediaSpec
import org.siloserver.silo.common.player.video.VideoPlayerTrackEntry
import org.siloserver.silo.model.playback.AudioPassthroughCapabilities
import org.siloserver.silo.model.playback.HdrCapabilities
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity

@UnstableApi
interface VideoPlaybackBackend {
    val kind: VideoPlaybackBackendKind
    val capabilities: VideoBackendCapabilities
    val player: Player

    /** Process-unique identity of the MediaItem most recently mounted on this backend. */
    val activeMountInstanceId: Long?
        get() = null

    fun mount(
        spec: VideoPlayerMediaSpec,
        startPositionMs: Long = spec.startPositionMs,
        playWhenReady: Boolean = true,
    )

    fun refresh(spec: VideoPlayerMediaSpec)

    /**
     * Emits the mount-tagged decoder mismatch when the mounted plan promised a
     * Dolby Vision Profile 8 base-layer route and the engine opened a decoder
     * that cannot honour it. Null while the promise holds or when the backend
     * has no such check.
     */
    val baseLayerDecoderMismatch: kotlinx.coroutines.flow.StateFlow<BaseLayerDecoderMismatch?>
        get() = kotlinx.coroutines.flow.MutableStateFlow(null)

    /**
     * The dynamic range the video decoder last put out, tagged with its
     * mount; read it through
     * [org.siloserver.silo.common.player.DecodedVideoDynamicRangeSample.rangeFor]
     * with [activeMountInstanceId]. Unknown for a backend that cannot tell.
     */
    val decodedDynamicRange: kotlinx.coroutines.flow.StateFlow<org.siloserver.silo.common.player.DecodedVideoDynamicRangeSample>
        get() = kotlinx.coroutines.flow.MutableStateFlow(org.siloserver.silo.common.player.DecodedVideoDynamicRangeSample.UNKNOWN)

    /**
     * The network path of the mounted stream, for the stats (contract v1 step
     * 11); null for a backend that cannot tell.
     */
    val connectionPath: kotlinx.coroutines.flow.Flow<org.siloserver.silo.common.player.ConnectionPathLabel?>
        get() = kotlinx.coroutines.flow.flowOf(null)

    /** Whether the mounted subtitle is waiting for the fonts attached to its video. */
    val loadingSubtitleFonts: kotlinx.coroutines.flow.Flow<Boolean>
        get() = kotlinx.coroutines.flow.flowOf(false)

    /** Live subtitle renderer name for the stats HUD (`libass`, `Media3Text`, etc.). */
    val subtitleRendererLabel: kotlinx.coroutines.flow.Flow<String>
        get() = kotlinx.coroutines.flow.flowOf(capabilities.subtitleRendering.name)

    fun selectSubtitle(track: VideoPlayerTrackEntry?): Boolean

    fun selectMountedSubtitle(
        identity: SubtitleIdentity,
    ): Boolean

    /** Compatibility bridge until every platform adapter publishes typed identity. */
    fun selectMountedSubtitle(
        subtitles: List<PlayerSubtitleInfo>,
        selectedIndex: Int,
    ): Boolean

    fun selectAudioTrack(track: VideoPlayerTrackEntry)

    /**
     * Returns whether presets were actually assigned; false = skipped.
     * [decodedAudioForSpeed]: solo playback runs at a speed other than 1x
     * (see [org.siloserver.silo.common.player.PlaybackSpeedAudioPolicy]).
     */
    fun applyTrackSelection(
        audioCaps: AudioPassthroughCapabilities,
        displayHdr: HdrCapabilities = HdrCapabilities(),
        preferredAudioLanguage: String? = null,
        preferredTextLanguage: String? = null,
        hdrEnabled: Boolean = true,
        decodedAudioForSpeed: Boolean = false,
    ): Boolean

    /**
     * After [applyTrackSelection] with `decodedAudioForSpeed`: whether the
     * mounted stream keeps bitstreaming its audio until it mounts again.
     */
    fun needsRemountForDecodedAudio(): Boolean = false

    fun release()
}
